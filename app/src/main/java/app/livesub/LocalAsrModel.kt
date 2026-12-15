package app.livesub

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * 手机本地用的模型（识别，以及全本地模式的翻译 TRANSLATION）。不放进安装包，第一次使用前在 App 里下载。
 * 识别模型都由 sherpa-onnx 作者导出：
 *
 * - SenseVoice Small（阿里开源，中日韩英粤，约 230 MB）：整段识别的模型，配合语音检测做“伪流式”。
 *   实测韩语比 Nemotron 准得多、抗噪声，也快得多。
 * - Nemotron 3.5 ASR Streaming 0.6B（NVIDIA，26 种语言，约 650 MB）：真正的流式模型。
 * - Qwen3-ASR 0.6B（阿里开源，30 种语言，约 940 MB）：整段识别，同样做伪流式。放歌时不容易乱认，
 *   说话时和 SenseVoice 差不多准，但慢十倍以上，手机上临时原文刷新会明显变慢。
 */
class LocalAsrModel(
    /** 设置里存的名字，不能改。 */
    val id: String,
    val name: String,
    /** 设置页里显示的选项。 */
    val label: String,
    private val dirName: String,
    val downloadUrl: String,
    val files: List<ModelFile>,
) {
    /** 设置页里显示的名字（按手机语言）。 */
    val displayLabel: String
        get() = when (id) {
            "sensevoice" -> tr(R.string.label_sensevoice)
            "qwen3-asr-0.6b" -> tr(R.string.label_qwen3)
            else -> label
        }

    /** sha256 用来在下完后核对内容：文件坏了的话识别引擎会直接崩溃，App 拦不住。 */
    class ModelFile(val name: String, val size: Long, val sha256: String)

    val totalBytes: Long = files.sumOf { it.size }

    fun dir(context: Context) = File(context.filesDir, "models/$dirName")

    fun file(context: Context, name: String) = File(dir(context), name)

    /** 所有文件都下完了。文件只有在大小和内容都核对过之后才会改成正式的名字。 */
    fun isReady(context: Context): Boolean = files.all { file(context, it.name).length() == it.size }

    /** 已经下了多少字节（含没下完的部分，用于显示进度）。 */
    fun downloadedBytes(context: Context): Long = ModelDownloader.downloadedBytes(dir(context), files)

    fun delete(context: Context) {
        dir(context).deleteRecursively()
    }

    companion object {
        val SENSEVOICE = LocalAsrModel(
            id = "sensevoice",
            name = "SenseVoice Small",
            label = "SenseVoice（推荐）",
            dirName = "sense-voice-zh-en-ja-ko-yue-int8-2024-07-17",
            downloadUrl = "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/",
            files = listOf(
                ModelFile(
                    "model.int8.onnx", 239_233_841L,
                    "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51",
                ),
                ModelFile(
                    "tokens.txt", 315_894L,
                    "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc",
                ),
            ),
        )

        val NEMOTRON = LocalAsrModel(
            id = "nemotron",
            name = "Nemotron 3.5 ASR Streaming 0.6B",
            label = "Nemotron",
            dirName = "nemotron-3.5-asr-streaming-0.6b-320ms-int8-2026-06-11",
            downloadUrl = "https://huggingface.co/csukuangfj2/sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-320ms-int8-2026-06-11/resolve/main/",
            files = listOf(
                ModelFile(
                    "encoder.int8.onnx", 657_601_518L,
                    "f79c3fcc149f268b54b7d5754bdc2ba5c47c16b1fc70d15728a56f6efbf60ca5",
                ),
                ModelFile(
                    "decoder.int8.onnx", 14_978_075L,
                    "19f9c98fc6d0a2c33a65a43b36fdb2e914c26c0aa9764be3aebc502a1e982fb0",
                ),
                ModelFile(
                    "joiner.int8.onnx", 9_504_438L,
                    "4101c7c679a0bc30483794b27a059e34e79232aa2068d78d51231a22c8b0d7ce",
                ),
                ModelFile(
                    "tokens.txt", 131_440L,
                    "729cc103155bafa785f9cd45746cd41cabe97eab7182fc04d594129587958f8a",
                ),
            ),
        )

        val QWEN3 = LocalAsrModel(
            id = "qwen3-asr-0.6b",
            name = "Qwen3-ASR 0.6B",
            label = "Qwen3-ASR 0.6B（慢）",
            dirName = "qwen3-asr-0.6B-int8-2026-03-25",
            downloadUrl = "https://huggingface.co/csukuangfj2/sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25/resolve/main/",
            files = listOf(
                ModelFile(
                    "decoder.int8.onnx", 755_914_231L,
                    "4f6885be5959ae26af3089d38ee7972c5fafbeeb1cf8d5e76eab6d8b61ca5771",
                ),
                ModelFile(
                    "encoder.int8.onnx", 182_491_662L,
                    "60748d3e6744a57c9c91e1b17424a6c2990567e8adceb0783940c03ed98fa9d9",
                ),
                ModelFile(
                    "conv_frontend.onnx", 44_148_281L,
                    "d22dc4423e0940e49884e903d2ea2f7e5567c14fc1aed97e4e26d6b8f208ef9e",
                ),
                ModelFile(
                    "tokenizer/vocab.json", 2_776_833L,
                    "ca10d7e9fb3ed18575dd1e277a2579c16d108e32f27439684afa0e10b1440910",
                ),
                ModelFile(
                    "tokenizer/merges.txt", 1_671_853L,
                    "8831e4f1a044471340f7c0a83d7bd71306a5b867e95fd870f74d0c5308a904d5",
                ),
                ModelFile(
                    "tokenizer/tokenizer_config.json", 12_487L,
                    "4942d005604266809309cabc9f4e9cb89ce855d59b14681fdc0e1cc62ea26c4c",
                ),
            ),
        )

        /** 设置页里的顺序。只能往后加：设置里存的是下标。 */
        val ALL = listOf(SENSEVOICE, NEMOTRON, QWEN3)

        /**
         * 本地翻译模型：腾讯混元 Hy-MT3 1.8B 的“实时字幕”微调版 StreamRevise（Apache-2.0），4 位量化。
         * 不是识别模型，借用同一套下载和核对。
         */
        val TRANSLATION = LocalAsrModel(
            id = "hy-mt3-streamrevise",
            name = "Hy-MT3 1.8B StreamRevise",
            label = "Hy-MT3 StreamRevise",
            dirName = "hy-mt3-1.8b-streamrevise-q4km",
            downloadUrl = "https://huggingface.co/febilly/Hy-MT3-1.8B-StreamRevise-GGUF/resolve/main/",
            files = listOf(
                ModelFile(
                    "Hy-MT3-1.8B-StreamRevise-Q4_K_M.gguf", 1_133_080_672L,
                    "857a2c94c3026d19f4e207863182ccddc8cc5a8adabaee8ecca351b1a8947597",
                ),
            ),
        )

        /** 全本地模式要的两个模型：识别 + 翻译。 */
        val FULL_LOCAL = listOf(SENSEVOICE, TRANSLATION)
    }
}

/**
 * 在后台下载本地识别模型。
 * - 断点续传：中途断了、App 被关了，下次接着下；
 * - 网络抖动时自动接着下，连续多次没有任何进展才报错；
 * - 每个文件下完后核对 SHA-256，不对就删掉重下。
 * 状态变化时在主线程调用 listener。
 */
/**
 * 本地识别模型同一时间只加载一份。
 *
 * 停止时识别线程常常正卡在一次识别里（native 调用，打断不了），要过一会儿才释放模型。
 * 这时马上重新开始的话，新旧两份模型（几百 MB 到近 1 GB）会同时在内存里，内存小的手机会被系统杀掉。
 * 新一次的识别线程先在这里等旧的释放（不在主线程上等，界面不卡）。
 */
object AsrModelGate {
    private val permit = java.util.concurrent.Semaphore(1)

    /**
     * 等上一次的模型释放。返回 true：拿到了，用完要 release()；
     * false：等太久，不再等（不用 release）；null：等的时候已经停止。
     */
    fun acquire(running: () -> Boolean, log: (String) -> Unit): Boolean? {
        var waited = 0L
        while (running()) {
            try {
                if (permit.tryAcquire(WAIT_STEP_MS, TimeUnit.MILLISECONDS)) {
                    if (waited > 0) log("上一次的识别模型已释放（等了 ${waited / 1000.0} 秒）")
                    return true
                }
            } catch (e: InterruptedException) {
                return null
            }
            waited += WAIT_STEP_MS
            if (waited == WAIT_STEP_MS) log("等上一次的识别模型释放…")
            if (waited >= MAX_WAIT_MS) {
                log("上一次的识别模型 ${MAX_WAIT_MS / 1000} 秒还没释放，不再等")
                return false
            }
        }
        return null
    }

    fun release() = permit.release()

    private const val WAIT_STEP_MS = 500L
    private const val MAX_WAIT_MS = 20_000L
}

object ModelDownloader {
    @Volatile var running = false
        private set
    @Volatile var verifying = false
        private set
    /** 正在下载的是哪个模型。 */
    @Volatile var model: LocalAsrModel? = null
        private set
    @Volatile var error: String? = null
        private set
    @Volatile private var cancelled = false
    /** 正在进行的下载请求：暂停时直接断开，不用等它超时（网络卡住时最长要等 30 秒）。 */
    @Volatile private var call: okhttp3.Call? = null

    /** 界面监听进度；在主线程上调用。 */
    var listener: (() -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private var lastNotify = 0L

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    fun start(context: Context, which: LocalAsrModel) = start(context, listOf(which))

    /** 依次下载几个模型（已经下完的跳过）。 */
    fun start(context: Context, models: List<LocalAsrModel>) {
        if (running || models.isEmpty()) return
        val app = context.applicationContext
        model = models.first()
        running = true
        cancelled = false
        error = null
        notifyNow()
        Thread({
            try {
                // 先查一遍总共还要多少空间，免得下到一半才发现不够
                checkSpace(models.first().dir(app), models.sumOf { it.totalBytes - it.downloadedBytes(app) })
                for (m in models) {
                    if (cancelled) break
                    if (m.isReady(app)) continue
                    model = m
                    notifyNow()
                    downloadAll(m.dir(app), m.downloadUrl, m.files)
                }
            } catch (e: Exception) {
                if (!cancelled) error = describe(e)
            } finally {
                verifying = false
                running = false
                notifyNow()
            }
        }, "ModelDownload").start()
    }

    private fun checkSpace(dir: File, remaining: Long) {
        var existing: File? = dir
        while (existing != null && !existing.exists()) existing = existing.parentFile
        val free = existing?.usableSpace ?: return
        if (free < remaining + SPACE_MARGIN) {
            throw IllegalStateException(
                tr(R.string.dl_err_space, mb(remaining + SPACE_MARGIN), mb(free))
            )
        }
    }

    fun cancel() {
        cancelled = true
        call?.cancel()
    }

    fun downloadedBytes(dir: File, files: List<LocalAsrModel.ModelFile>): Long = files.sumOf { spec ->
        if (File(dir, spec.name).length() == spec.size) {
            spec.size
        } else {
            partFile(dir, spec.name).length().coerceAtMost(spec.size)
        }
    }

    private fun partFile(dir: File, name: String) = File(dir, "$name.part")

    /** 下载 files 里还没下完的文件到 dir。出错抛异常；被取消时直接返回。 */
    internal fun downloadAll(dir: File, baseUrl: String, files: List<LocalAsrModel.ModelFile>) {
        dir.mkdirs()
        checkSpace(dir, files.sumOf { it.size } - downloadedBytes(dir, files))
        for (spec in files) {
            if (cancelled) return
            val done = File(dir, spec.name)
            if (done.length() == spec.size) continue
            done.delete()
            val part = partFile(dir, spec.name)
            part.parentFile?.mkdirs() // 有的文件在子目录里（tokenizer/…）
            var badHashes = 0
            while (true) {
                if (part.length() > spec.size) part.delete()
                fetch(baseUrl + spec.name, spec, part)
                if (cancelled) return
                verifying = true
                notifyNow()
                val ok = sha256(part) == spec.sha256
                verifying = false
                if (ok) break
                part.delete()
                if (++badHashes >= 2) throw IllegalStateException(tr(R.string.dl_err_hash, spec.name))
            }
            if (!part.renameTo(done)) throw IllegalStateException(tr(R.string.dl_err_save, spec.name))
            notifyNow()
        }
    }

    /**
     * 同一个文件的几个下载地址。huggingface.co 在中国大陆连不上，备用国内常用的镜像 hf-mirror.com
     * （内容和原站一样；下完都核对 SHA-256，镜像给的内容不对也会发现）。
     */
    internal fun mirrors(url: String): List<String> =
        if (url.startsWith(HF)) listOf(url, HF_MIRROR + url.removePrefix(HF)) else listOf(url)

    /** 上一次能下载的是第几个地址：下一个文件先从它开始试。 */
    @Volatile private var preferredMirror = 0

    /**
     * 把 part 下到 spec.size 为止。网络出错时接着下；有备用地址时，连续两次没有进展就换一个地址；
     * 连续 MAX_STALLS 次一点进展都没有才放弃。
     */
    private fun fetch(url: String, spec: LocalAsrModel.ModelFile, part: File) {
        val urls = mirrors(url)
        var index = preferredMirror.coerceIn(urls.indices)
        var stalls = 0
        while (part.length() < spec.size && !cancelled) {
            val before = part.length()
            try {
                fetchOnce(urls[index], part)
                if (part.length() > spec.size) throw IllegalStateException(tr(R.string.dl_err_bigger, spec.name))
                if (part.length() < spec.size && part.length() == before) throw java.io.IOException(tr(R.string.dl_err_ended))
            } catch (e: java.io.IOException) {
                if (cancelled) return
                if (part.length() > before) {
                    stalls = 0
                    preferredMirror = index
                } else {
                    stalls++
                }
                if (stalls >= MAX_STALLS) throw e
                if (urls.size > 1 && stalls % 2 == 0) {
                    index = (index + 1) % urls.size
                    LogStore.log("下载", "${spec.name}：换用 ${urls[index].substringAfter("://").substringBefore('/')} 下载")
                }
                try {
                    Thread.sleep(RETRY_DELAY_MS)
                } catch (ie: InterruptedException) {
                    return
                }
            }
        }
    }

    private fun fetchOnce(url: String, part: File) {
        val offset = part.length()
        val request = Request.Builder()
            .url(url)
            .apply { if (offset > 0) header("Range", "bytes=$offset-") }
            .build()
        val c = client.newCall(request)
        call = c
        if (cancelled) c.cancel()
        c.execute().use { response ->
            val append = when (response.code) {
                206 -> true
                200 -> false // 服务器不支持续传：从头下
                in 500..599, 429 -> throw java.io.IOException(tr(R.string.dl_err_unavailable, response.code))
                416 -> {
                    // 续传的位置超出了文件（服务器上的文件变了）：从头下
                    part.delete()
                    throw java.io.IOException("续传位置不对，从头下载")
                }
                // 403 等：这个地址不让下（huggingface.co 对部分地区就这样），换备用地址试
                in 400..499 -> throw java.io.IOException(tr(R.string.dl_err_refused, response.code))
                else -> throw IllegalStateException(tr(R.string.dl_err_code, response.code))
            }
            val body = response.body ?: throw java.io.IOException(tr(R.string.dl_err_empty))
            FileOutputStream(part, append).use { out ->
                val input = body.byteStream()
                val buffer = ByteArray(64 * 1024)
                while (!cancelled) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    notifyThrottled()
                }
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun describe(e: Exception): String = when {
        TlsCheck.isCertError(e) -> tr(R.string.dl_err_tls)
        e is java.net.UnknownHostException || e is java.net.ConnectException ->
            tr(R.string.dl_err_unreachable)
        e is java.net.SocketTimeoutException -> tr(R.string.dl_err_timeout)
        else -> e.message ?: e.javaClass.simpleName
    }

    private fun notifyThrottled() {
        val now = SystemClock.uptimeMillis()
        if (now - lastNotify < 500) return
        lastNotify = now
        notifyNow()
    }

    private fun notifyNow() {
        main.post { listener?.invoke() }
    }

    fun mb(bytes: Long): Long = bytes / (1024 * 1024)

    /** 下完后至少留出的空间，免得把手机塞满。 */
    private const val SPACE_MARGIN = 200L * 1024 * 1024
    /** 有备用地址时两个地址各试三次。 */
    private const val MAX_STALLS = 6
    private const val HF = "https://huggingface.co/"
    private const val HF_MIRROR = "https://hf-mirror.com/"
    private const val RETRY_DELAY_MS = 2000L
}
