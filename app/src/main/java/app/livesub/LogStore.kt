package app.livesub

import android.content.Context
import android.os.Build
import android.os.SystemClock
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 运行日志：每次开始翻译新建一个文件，保存在 App 私有目录 files/logs/ 下，只保留最近 10 个。
 * - 写入在后台线程进行，不阻塞界面和录音。
 * - API Key 会被替换成 ***，不会写进日志。
 * - 单个文件最多 8 MB，超过后停止写入并注明。
 */
object LogStore {
    private const val MAX_FILES = 10
    private const val MAX_BYTES = 8L * 1024 * 1024
    private const val FLUSH_EVERY_MS = 1000L

    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "log-writer").apply { isDaemon = true } }
    // DateTimeFormatter 可以多线程同时用（log 会在录音、识别、网络、主线程上同时调用；SimpleDateFormat 不行）
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    private val nameFormat = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    @Volatile private var enabled = false
    @Volatile private var secrets: List<String> = emptyList()
    // 以下只在 io 线程访问
    private var writer: BufferedWriter? = null
    private var file: File? = null
    private var written = 0L
    private var lastFlush = 0L
    private var truncated = false

    fun logDir(context: Context): File = File(context.filesDir, "logs")

    /** 开始一次新的翻译会话。enabled=false 时什么都不写。 */
    /** keys：要从日志里隐去的 API Key（混合模式会同时用到两个）。 */
    fun startSession(context: Context, enabled: Boolean, keys: List<String>, header: List<String>) {
        this.enabled = enabled
        this.secrets = keys.filter { it.length >= 8 }
        if (!enabled) return
        val dir = logDir(context)
        val appVersion = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
        } catch (e: Exception) {
            "?"
        }
        io.execute {
            closeWriter()
            dir.mkdirs()
            // 只保留最近的几个日志文件
            dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(MAX_FILES - 1)?.forEach { it.delete() }
            val f = File(dir, "livesub-${nameFormat.format(LocalDateTime.now())}.log")
            file = f
            writer = BufferedWriter(FileWriter(f, true))
            written = 0
            truncated = false
            writeLine("==== Livesub $appVersion · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            header.forEach { writeLine("==== $it") }
        }
    }

    fun log(tag: String, message: String) {
        if (!enabled) return
        val line = "${timeFormat.format(LocalTime.now())} [$tag] ${redact(message)}"
        io.execute { writeLine(line) }
    }

    fun endSession(reason: String) {
        if (!enabled) return
        log("session", "结束：$reason")
        enabled = false
        io.execute { closeWriter() }
    }

    /** 把还在缓冲区里的内容写进文件（导出前调用），最多等 2 秒。 */
    fun flushBlocking() {
        try {
            io.submit { writer?.flush() }.get(2, TimeUnit.SECONDS)
        } catch (e: Exception) {
            // 忽略
        }
    }

    /** 最近的一个日志文件。 */
    fun latestFile(context: Context): File? =
        logDir(context).listFiles()?.filter { it.isFile && it.length() > 0 }?.maxByOrNull { it.lastModified() }

    private fun redact(text: String): String {
        var t = text
        for (s in secrets) t = t.replace(s, "***")
        return t
    }

    private fun writeLine(line: String) {
        val w = writer ?: return
        if (truncated) return
        try {
            // 按实际写进文件的 UTF-8 字节数算（一个汉字、韩文字占 3 个字节）
            val size = utf8Bytes(line) + 1
            if (written + size > MAX_BYTES) {
                w.write("…… 日志超过 ${MAX_BYTES / 1024 / 1024} MB，之后的内容不再记录\n")
                w.flush()
                truncated = true
                return
            }
            w.write(line)
            w.write("\n")
            written += size
            val now = SystemClock.uptimeMillis()
            if (now - lastFlush > FLUSH_EVERY_MS) {
                w.flush()
                lastFlush = now
            }
        } catch (e: Exception) {
            // 写日志失败不影响翻译
        }
    }

    private fun utf8Bytes(s: String): Int {
        var n = 0
        var i = 0
        while (i < s.length) {
            val c = s[i]
            n += when {
                c.code < 0x80 -> 1
                c.code < 0x800 -> 2
                Character.isHighSurrogate(c) && i + 1 < s.length -> { i++; 4 }
                else -> 3
            }
            i++
        }
        return n
    }

    private fun closeWriter() {
        try {
            writer?.flush()
            writer?.close()
        } catch (e: Exception) {
            // 忽略
        }
        writer = null
    }

    /** 日志里原文/译文最多保留多长，避免文件太大。 */
    fun clip(text: String, max: Int = 200): String =
        if (text.length <= max) text else text.take(max) + "…(${text.length}字)"
}
