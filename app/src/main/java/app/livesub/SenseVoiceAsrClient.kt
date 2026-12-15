package app.livesub

import android.content.Context
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineQwen3AsrModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 本地原文：在手机上用 SenseVoice 或 Qwen3-ASR 识别，不联网。
 *
 * 这两个模型只能识别一整段声音，不能边听边出字，所以做成“伪流式”：
 * - 语音检测（Silero VAD）判断什么时候开始说话、什么时候说完；
 * - 说话过程中每隔约 0.5 秒把这一段到目前为止的声音整个识别一次，作为临时原文；
 * - 停顿后把这一段最后识别一次定稿。
 * 一段超过 12 秒还没停（背景音乐、人声一直不断时常见），就在最近 3 秒里最安静的地方切开，免得越算越慢。
 *
 * 声音由录音线程交进来，放进队列，由单独的识别线程处理；算不过来时只保留最近约 3 秒。
 */
class SenseVoiceAsrClient(
    context: Context,
    /** SENSEVOICE 或 QWEN3：两个都是整段识别的模型，伪流式的做法一样。 */
    private val model: LocalAsrModel,
    private val sourceLang: String,
    private val listener: Translator.Listener,
) : Translator {
    private val app = context.applicationContext
    private val queue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var running = false
    private var thread: Thread? = null

    override fun start() {
        running = true
        thread = Thread({ run() }, "SenseVoice").also { it.start() }
    }

    override fun sendAudio(pcm: ByteArray) {
        if (!running) return
        // 必须复制：录音线程会反复使用同一块内存
        queue.offer(pcm.copyOf())
    }

    override fun stop() {
        running = false
        thread?.interrupt()
        thread = null
        queue.clear()
    }

    private fun log(text: String) = LogStore.log("原文", text)

    private fun fail(message: String) {
        running = false
        queue.clear()
        listener.onFatal(message)
    }

    private fun run() {
        if (!model.isReady(app)) {
            fail(tr(R.string.err_asr_not_downloaded))
            return
        }
        listener.onStatus(tr(R.string.status_loading_asr))
        val permit = AsrModelGate.acquire({ running }, ::log) ?: return
        try {
            loadAndRun()
        } finally {
            if (permit) AsrModelGate.release()
        }
    }

    private fun loadAndRun() {
        val loadStart = SystemClock.elapsedRealtime()
        val language = sourceLang.ifEmpty { "auto" }
        var rec: OfflineRecognizer? = null
        val recognizer: OfflineRecognizer
        val vad: Vad
        try {
            recognizer = OfflineRecognizer(config = OfflineRecognizerConfig(modelConfig = modelConfig(language)))
            rec = recognizer
            vad = Vad(
                assetManager = app.assets,
                config = VadModelConfig(
                    sileroVadModelConfig = SileroVadModelConfig(
                        model = "silero_vad.onnx",
                        threshold = 0.5f,
                        // 停顿 0.8 秒算说完一段：太短会把一句话切成几段，后半段单独识别、翻译都不准
                        minSilenceDuration = 0.8f,
                        minSpeechDuration = 0.25f,
                        windowSize = VAD_WINDOW,
                        maxSpeechDuration = 30f,
                    ),
                    sampleRate = SAMPLE_RATE,
                    numThreads = 1,
                ),
            )
        } catch (e: Throwable) {
            // 识别模型已经加载、语音检测模型加载失败时，识别模型也要释放（不然几百 MB 一直占着）
            rec?.release()
            fail(tr(R.string.err_asr_load, e.message ?: e.javaClass.simpleName))
            return
        }
        log(
            "本地识别：${model.name}（伪流式），语言 ${if (slow) "自动" else language}，" +
                "加载用了 ${(SystemClock.elapsedRealtime() - loadStart) / 100 / 10.0} 秒"
        )
        queue.clear()
        listener.onStatus(tr(R.string.status_asr_ready))
        try {
            loop(recognizer, vad)
        } catch (e: Throwable) {
            if (running) fail(tr(R.string.err_asr, e.message ?: e.javaClass.simpleName))
        } finally {
            vad.release()
            recognizer.release()
        }
    }

    /** 当前这一段的声音（每块 100 ms）和每块的音量。 */
    private val chunks = ArrayList<FloatArray>()
    private val levels = ArrayList<Float>()
    private var lastPreview = ""
    private var statDecodeMs = 0L

    private fun loop(recognizer: OfflineRecognizer, vad: Vad) {
        val autoGain = AutoGain()
        val window = FloatArray(VAD_WINDOW)
        var windowFill = 0
        var started = false
        var sinceDecode = 0
        var interval = PREVIEW_MIN_SAMPLES
        // 统计
        var statAudioMs = 0L
        var statDroppedMs = 0L
        var statSince = SystemClock.elapsedRealtime()

        while (running) {
            val pcm = try {
                queue.poll(500, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                break
            } ?: continue
            while (queue.size > maxQueue) {
                queue.poll()?.let { statDroppedMs += it.size / 2 * 1000L / SAMPLE_RATE }
            }

            val samples = FloatArray(pcm.size / 2)
            autoGain.apply(pcm, samples)
            statAudioMs += samples.size * 1000L / SAMPLE_RATE

            // 语音检测按固定 512 个采样一窗来算
            var i = 0
            while (i < samples.size) {
                val n = minOf(VAD_WINDOW - windowFill, samples.size - i)
                System.arraycopy(samples, i, window, windowFill, n)
                windowFill += n
                i += n
                if (windowFill == VAD_WINDOW) {
                    vad.acceptWaveform(window.copyOf())
                    windowFill = 0
                }
            }

            chunks.add(samples)
            levels.add(rms(samples))

            if (!started) {
                if (vad.isSpeechDetected()) {
                    started = true
                    sinceDecode = 0
                } else {
                    // 没在说话：只留最近 0.4 秒，作为下一段开头的余量（检测到说话总会晚一点）
                    trimTo(PRE_ROLL_CHUNKS)
                }
            }
            if (started) {
                sinceDecode += samples.size
                val ended = !vad.empty()
                while (!vad.empty()) vad.pop()
                when {
                    ended -> {
                        finish(recognizer, chunks.size, "停顿")
                        trimTo(PRE_ROLL_CHUNKS)
                        started = false
                        sinceDecode = 0
                    }
                    chunks.size >= MAX_SEGMENT_CHUNKS -> {
                        // 一直没停：在最近 3 秒里找最安静的一块，从那里切开
                        val from = chunks.size - CUT_SEARCH_CHUNKS
                        var cut = from
                        for (k in from until chunks.size - 1) if (levels[k] < levels[cut]) cut = k
                        finish(recognizer, cut + 1, "超过 ${MAX_SEGMENT_CHUNKS / 10} 秒")
                        sinceDecode = 0
                    }
                    sinceDecode >= interval -> {
                        val t0 = SystemClock.elapsedRealtime()
                        val text = clean(recognize(recognizer, chunks.size).first, chunks.size / 10.0)
                        val took = SystemClock.elapsedRealtime() - t0
                        sinceDecode = 0
                        // 手机算得慢时自动放慢：两次识别之间至少隔识别耗时的 3 倍
                        interval = maxOf(PREVIEW_MIN_SAMPLES, (took * 3 * SAMPLE_RATE / 1000).toInt())
                        if (text != lastPreview) {
                            lastPreview = text
                            if (text.isNotEmpty()) listener.onInputPreview(text)
                        }
                    }
                }
            }

            val now = SystemClock.elapsedRealtime()
            if (now - statSince >= STAT_INTERVAL_MS) {
                val load = if (statAudioMs > 0) statDecodeMs * 100 / statAudioMs else 0
                log(
                    "本地识别：${statAudioMs / 1000} 秒声音用了 ${statDecodeMs / 100 / 10.0} 秒算完（占 $load%）" +
                        "，音量放大 ${(autoGain.gain * 10).toInt() / 10.0} 倍" +
                        if (statDroppedMs > 0) "，算不过来丢掉了 ${statDroppedMs / 100 / 10.0} 秒" else ""
                )
                statAudioMs = 0
                statDecodeMs = 0
                statDroppedMs = 0
                statSince = now
            }
        }
    }

    /** 把前 count 块定稿成一段原文，并从当前段里去掉。 */
    private fun finish(recognizer: OfflineRecognizer, count: Int, why: String) {
        val (raw, event) = recognize(recognizer, count)
        val seconds = count / 10.0
        val text = clean(raw, seconds)
        repeat(count) {
            chunks.removeAt(0)
            levels.removeAt(0)
        }
        val note = if (event.isNotEmpty() && event != "Speech") "，声音类型 $event" else ""
        if (text.isNotEmpty()) {
            log("原文（$why，${seconds} 秒$note）：$text")
            listener.onInputPreview("")
            listener.onInput("$text ")
        } else {
            if (raw.isNotBlank()) {
                log("过滤掉（$why，${seconds} 秒$note，像是唱歌或背景声）：$raw")
            } else if (note.isNotEmpty()) {
                log("没有识别出文字（$why，${seconds} 秒$note）")
            }
            // 临时原文显示过、定稿却是空的（比如只是背景歌声）：收起
            if (lastPreview.isNotEmpty()) listener.onInput("")
        }
        lastPreview = ""
    }

    /** 识别前 count 块，返回（原始文字, 声音类型）。 */
    private fun recognize(recognizer: OfflineRecognizer, count: Int): Pair<String, String> {
        var total = 0
        for (k in 0 until count) total += chunks[k].size
        val audio = FloatArray(total)
        var pos = 0
        for (k in 0 until count) {
            System.arraycopy(chunks[k], 0, audio, pos, chunks[k].size)
            pos += chunks[k].size
        }
        val t0 = SystemClock.elapsedRealtime()
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(audio, SAMPLE_RATE)
            recognizer.decode(stream)
            val result = recognizer.getResult(stream)
            return result.text.trim() to result.event.trim('<', '|', '>', ' ')
        } finally {
            stream.release()
            statDecodeMs += SystemClock.elapsedRealtime() - t0
        }
    }

    /** 整理识别结果；像是唱歌、背景声被误认出来的零碎文字返回空字符串。seconds 是这段声音的长度。 */
    private fun clean(raw: String, seconds: Double): String {
        var text = raw.trim()
        if (sourceLang == "ko") {
            // 视频是韩语：背景里的日语歌词、人声被认成的假名和汉字去掉
            text = KoreanText.dropHan(KoreanText.dropKana(text))
        }
        // SenseVoice 的韩语输出常多出空格，修正一下（选“自动识别”时也要修；不含韩文的文字原样不动）。
        // Qwen3-ASR 的空格本来就是对的
        if (!slow && (sourceLang == "ko" || sourceLang.isEmpty())) text = KoreanText.fixSpacing(text)
        return if (KoreanText.looksLikeNoise(text, seconds)) "" else text
    }

    /** Qwen3-ASR 比 SenseVoice 慢十倍以上：多用几个线程，识别期间允许多积压一些声音。 */
    private val slow = model === LocalAsrModel.QWEN3
    private val maxQueue = if (slow) 100 else 30

    private fun modelConfig(language: String): OfflineModelConfig =
        if (slow) {
            OfflineModelConfig(
                qwen3Asr = OfflineQwen3AsrModelConfig(
                    convFrontend = model.file(app, "conv_frontend.onnx").absolutePath,
                    encoder = model.file(app, "encoder.int8.onnx").absolutePath,
                    decoder = model.file(app, "decoder.int8.onnx").absolutePath,
                    tokenizer = model.file(app, "tokenizer").absolutePath,
                ),
                numThreads = 4,
                provider = "cpu",
            )
        } else {
            OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = model.file(app, "model.int8.onnx").absolutePath,
                    language = language,
                    useInverseTextNormalization = true,
                ),
                tokens = model.file(app, "tokens.txt").absolutePath,
                numThreads = 2,
                provider = "cpu",
            )
        }

    private fun trimTo(keep: Int) {
        while (chunks.size > keep) {
            chunks.removeAt(0)
            levels.removeAt(0)
        }
    }

    private fun rms(samples: FloatArray): Float {
        var sum = 0.0
        for (v in samples) sum += v * v
        return Math.sqrt(sum / samples.size.coerceAtLeast(1)).toFloat()
    }

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val VAD_WINDOW = 512
        /** 每块 100 ms。 */
        private const val PRE_ROLL_CHUNKS = 4
        private const val MAX_SEGMENT_CHUNKS = 120
        private const val CUT_SEARCH_CHUNKS = 30
        /** 临时原文最快每 0.5 秒更新一次。 */
        private const val PREVIEW_MIN_SAMPLES = SAMPLE_RATE / 2
        private const val STAT_INTERVAL_MS = 10_000L
    }
}
