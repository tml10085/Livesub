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
 * 本地原文识别用的模型：NVIDIA Nemotron 3.5 ASR Streaming 0.6B（int8，320 ms 一块），
 * 由 sherpa-onnx 作者导出成手机能跑的格式。支持日、韩、英等 26 种语言，中文效果一般。
 * 模型约 680 MB，不放进安装包，第一次使用前在 App 里下载。
 */
object LocalAsrModel {
    const val NAME = "Nemotron 3.5 ASR Streaming 0.6B"

    private const val DIR = "nemotron-3.5-asr-streaming-0.6b-320ms-int8-2026-06-11"
    private const val BASE_URL =
        "https://huggingface.co/csukuangfj2/sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-320ms-int8-2026-06-11/resolve/main/"

    class ModelFile(val name: String, val size: Long) {
        val url: String get() = BASE_URL + name
    }

    val FILES = listOf(
        ModelFile("encoder.int8.onnx", 657_601_518L),
        ModelFile("decoder.int8.onnx", 14_978_075L),
        ModelFile("joiner.int8.onnx", 9_504_438L),
        ModelFile("tokens.txt", 131_440L),
    )

    val totalBytes: Long = FILES.sumOf { it.size }

    fun dir(context: Context) = File(context.filesDir, "models/$DIR")

    fun file(context: Context, name: String) = File(dir(context), name)

    fun partFile(context: Context, name: String) = File(dir(context), "$name.part")

    /** 所有文件都下完了（大小完全对得上）。 */
    fun isReady(context: Context): Boolean = FILES.all { file(context, it.name).length() == it.size }

    /** 已经下了多少字节（含没下完的部分，用于显示进度和断点续传）。 */
    fun downloadedBytes(context: Context): Long = FILES.sumOf { spec ->
        val done = file(context, spec.name)
        if (done.length() == spec.size) spec.size else partFile(context, spec.name).length().coerceAtMost(spec.size)
    }

    fun delete(context: Context) {
        dir(context).deleteRecursively()
    }
}

/**
 * 在后台下载本地识别模型，支持断点续传：中途断了、App 被关了，下次接着下。
 * 状态变化时在主线程调用 listener。
 */
object ModelDownloader {
    @Volatile var running = false
        private set
    @Volatile var error: String? = null
        private set
    @Volatile private var cancelled = false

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

    fun start(context: Context) {
        if (running) return
        val app = context.applicationContext
        running = true
        cancelled = false
        error = null
        notifyNow()
        Thread({
            try {
                download(app)
            } catch (e: Exception) {
                if (!cancelled) error = describe(e)
            } finally {
                running = false
                notifyNow()
            }
        }, "ModelDownload").start()
    }

    fun cancel() {
        cancelled = true
    }

    private fun download(context: Context) {
        val dir = LocalAsrModel.dir(context)
        dir.mkdirs()
        val remaining = LocalAsrModel.totalBytes - LocalAsrModel.downloadedBytes(context)
        if (dir.usableSpace < remaining + SPACE_MARGIN) {
            throw IllegalStateException(
                "手机存储空间不够：还需要约 ${mb(remaining + SPACE_MARGIN)} MB，现在只剩 ${mb(dir.usableSpace)} MB"
            )
        }
        for (spec in LocalAsrModel.FILES) {
            if (cancelled) return
            val done = LocalAsrModel.file(context, spec.name)
            if (done.length() == spec.size) continue
            done.delete()
            val part = LocalAsrModel.partFile(context, spec.name)
            if (part.length() > spec.size) part.delete()
            if (part.length() < spec.size) downloadFile(spec, part)
            if (cancelled) return
            if (part.length() != spec.size) {
                part.delete()
                throw IllegalStateException("${spec.name} 大小不对，已删除，请重新下载")
            }
            if (!part.renameTo(done)) throw IllegalStateException("无法保存 ${spec.name}")
        }
    }

    private fun downloadFile(spec: LocalAsrModel.ModelFile, part: File) {
        val offset = part.length()
        val request = Request.Builder()
            .url(spec.url)
            .apply { if (offset > 0) header("Range", "bytes=$offset-") }
            .build()
        client.newCall(request).execute().use { response ->
            val append = when (response.code) {
                206 -> true
                200 -> false // 服务器不支持续传：从头下
                else -> throw IllegalStateException("服务器返回 ${response.code}")
            }
            val body = response.body ?: throw IllegalStateException("服务器没有返回内容")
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

    private fun describe(e: Exception): String = when {
        TlsCheck.isCertError(e) -> "网络拦截了加密连接（eduroam 等校园网常见），请换个网络"
        e is java.net.UnknownHostException -> "连不上 huggingface.co，请检查网络"
        e is java.net.SocketTimeoutException -> "网络超时，可以再点一次继续下载"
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
}
