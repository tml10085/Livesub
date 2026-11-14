package app.livesub

import android.content.Context
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizerResult
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 本地原文：在手机上用 Nemotron 流式识别，边说边出字，不联网。
 *
 * 声音由录音线程交进来，放进队列，由单独的识别线程处理，录音线程不会被拖慢。
 * 手机算不过来时队列会变长：超过约 3 秒就丢掉最旧的声音，免得原文越来越晚，并写进日志。
 */
class LocalAsrClient(
    context: Context,
    private val sourceLang: String,
    private val listener: Translator.Listener,
) : Translator {
    private val app = context.applicationContext
    private val queue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var running = false
    private var thread: Thread? = null

    override fun start() {
        running = true
        thread = Thread({ run() }, "LocalAsr").also { it.start() }
    }

    override fun sendAudio(pcm: ByteArray) {
        if (!running) return
        // 必须复制：录音线程每 100 ms 都往同一块内存里写新的声音，
        // 直接把它放进队列的话，识别线程稍慢一点，读到的就是后面的声音（重复一块、丢一块）
        queue.offer(pcm.copyOf())
    }

    override fun stop() {
        running = false
        thread?.interrupt()
        thread = null
        queue.clear()
    }

    private fun log(text: String) = LogStore.log("原文", text)

    /** 无法继续：不再收声音，并通知上层改用别的原文来源。 */
    private fun fail(message: String) {
        running = false
        queue.clear()
        listener.onFatal(message)
    }

    private fun run() {
        if (!LocalAsrModel.isReady(app)) {
            fail("本地识别模型还没下载完")
            return
        }
        listener.onStatus("正在加载本地识别模型…")
        val loadStart = SystemClock.elapsedRealtime()
        val recognizer: OnlineRecognizer
        val stream: OnlineStream
        try {
            recognizer = OnlineRecognizer(config = recognizerConfig())
            stream = recognizer.createStream()
        } catch (e: Throwable) {
            // 没有对应的 native 库（不是 64 位 ARM 手机）时是 UnsatisfiedLinkError，属于 Error
            fail("本地识别模型加载失败：${e.message ?: e.javaClass.simpleName}")
            return
        }
        val language = sourceLang.ifEmpty { "auto" }
        try {
            stream.setOption("language", language)
        } catch (e: Throwable) {
            log("无法指定识别语言（$language）：${e.message}")
        }
        log(
            "本地识别：${LocalAsrModel.NAME}，语言 $language，" +
                "加载用了 ${(SystemClock.elapsedRealtime() - loadStart) / 100 / 10.0} 秒"
        )
        queue.clear() // 加载期间积下的声音已经过时了
        listener.onStatus("本地识别已就绪")
        try {
            loop(recognizer, stream)
        } catch (e: Throwable) {
            if (running) fail("本地识别出错：${e.message ?: e.javaClass.simpleName}")
        } finally {
            stream.release()
            recognizer.release()
        }
    }

    private fun loop(recognizer: OnlineRecognizer, stream: OnlineStream) {
        var samples = FloatArray(0)
        var lastPreview = ""
        // 统计：多少秒声音、算了多少时间、丢了多少
        var statAudioMs = 0L
        var statDecodeMs = 0L
        var statDroppedMs = 0L
        var statSince = SystemClock.elapsedRealtime()
        var statGain = 1f
        var envelope = INITIAL_ENVELOPE

        while (running) {
            val pcm = try {
                queue.poll(500, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                break
            } ?: continue

            // 算不过来：只保留最近约 3 秒
            while (queue.size > MAX_QUEUE) {
                queue.poll()?.let { statDroppedMs += chunkMs(it) }
            }

            val count = pcm.size / 2
            if (samples.size != count) samples = FloatArray(count)
            var peak = 0f
            for (i in 0 until count) {
                val s = (pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xFF)
                val v = s.toShort() / 32768f
                samples[i] = v
                val a = if (v < 0) -v else v
                if (a > peak) peak = a
            }
            // 自动音量：手机媒体音量开得小时录到的声音也很小，模型会丢音节。
            // 跟踪最近的最大音量（约 20 秒慢慢回落），把它放大到合适的水平；纯底噪不放大太多。
            envelope = maxOf(peak, envelope * ENVELOPE_DECAY, MIN_ENVELOPE)
            val gain = (TARGET_PEAK / envelope).coerceIn(1f, MAX_GAIN)
            if (gain > 1.05f) {
                for (i in 0 until count) samples[i] = (samples[i] * gain).coerceIn(-1f, 1f)
            }
            statGain = gain

            val t0 = SystemClock.elapsedRealtime()
            stream.acceptWaveform(samples, SAMPLE_RATE)
            while (recognizer.isReady(stream)) recognizer.decode(stream)
            val text = textOf(recognizer.getResult(stream))
            val endpoint = recognizer.isEndpoint(stream)
            if (endpoint) recognizer.reset(stream)
            statDecodeMs += SystemClock.elapsedRealtime() - t0
            statAudioMs += chunkMs(pcm)

            if (endpoint) {
                if (text.isNotEmpty()) {
                    log("原文：$text")
                    listener.onInputPreview("")
                    listener.onInput("$text ")
                }
                lastPreview = ""
            } else if (text != lastPreview) {
                lastPreview = text
                listener.onInputPreview(text)
            }

            val now = SystemClock.elapsedRealtime()
            if (now - statSince >= STAT_INTERVAL_MS) {
                val load = if (statAudioMs > 0) statDecodeMs * 100 / statAudioMs else 0
                log(
                    "本地识别：${statAudioMs / 1000} 秒声音用了 ${statDecodeMs / 100 / 10.0} 秒算完（占 $load%）" +
                        "，音量放大 ${(statGain * 10).toInt() / 10.0} 倍" +
                        if (statDroppedMs > 0) "，算不过来丢掉了 ${statDroppedMs / 100 / 10.0} 秒" else ""
                )
                statAudioMs = 0
                statDecodeMs = 0
                statDroppedMs = 0
                statSince = now
            }
        }
    }

    private fun recognizerConfig() = OnlineRecognizerConfig(
        modelConfig = OnlineModelConfig(
            transducer = OnlineTransducerModelConfig(
                encoder = LocalAsrModel.file(app, "encoder.int8.onnx").absolutePath,
                decoder = LocalAsrModel.file(app, "decoder.int8.onnx").absolutePath,
                joiner = LocalAsrModel.file(app, "joiner.int8.onnx").absolutePath,
            ),
            tokens = LocalAsrModel.file(app, "tokens.txt").absolutePath,
            numThreads = NUM_THREADS,
            // 留空让 sherpa-onnx 自己认模型类型
            modelType = "",
            provider = "cpu",
            debug = false,
        ),
        enableEndpoint = true,
        decodingMethod = "greedy_search",
        // 断句：说过话后停 1.2 秒、或一直没话 2 秒、或一段超过 15 秒，就把这段定下来。
        // 停顿给得短（0.8 秒）时，一句话中间换口气就会被切成两段，后半段单独翻译出来意思不对
        endpointConfig = EndpointConfig(
            rule1 = EndpointRule(false, 2.0f, 0.0f),
            rule2 = EndpointRule(true, 1.2f, 0.0f),
            rule3 = EndpointRule(false, 0.0f, 15.0f),
        ),
    )

    /**
     * 识别结果的文字。不直接用 result.text：sherpa-onnx 拼字时把韩文当成中日文，
     * 会删掉词之间的空格（"조국이당신을위해…"）。按识别出的片段自己拼，空格就保留下来；
     * 中文、日文的片段本来就不带空格，结果不变。
     */
    private fun textOf(result: OnlineRecognizerResult): String {
        if (result.tokens.isEmpty()) return result.text.trim()
        return result.tokens.joinToString("").replace('\u2581', ' ').replace(SPACES, " ").trim()
    }

    private fun chunkMs(pcm: ByteArray): Long = pcm.size / 2 * 1000L / SAMPLE_RATE

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val NUM_THREADS = 2
        /** 最多积压约 3 秒（每块 100 ms）。 */
        private const val MAX_QUEUE = 30
        private const val STAT_INTERVAL_MS = 10_000L
        /** 放大后的目标峰值（满量程为 1）。 */
        private const val TARGET_PEAK = 0.3f
        private const val MAX_GAIN = 30f
        /** 低于这个水平当作底噪，不再继续放大。 */
        private const val MIN_ENVELOPE = TARGET_PEAK / MAX_GAIN
        private const val INITIAL_ENVELOPE = 0.05f
        /** 每 100 ms 回落一点：约 20 秒降到三分之一。 */
        private const val ENVELOPE_DECAY = 0.9945f
        private val SPACES = Regex("\\s+")
    }
}
