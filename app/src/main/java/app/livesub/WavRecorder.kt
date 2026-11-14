package app.livesub

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 测试录音：把送去识别的 16 kHz 单声道声音存成 WAV（最多 MAX_SECONDS 秒，约 10 MB），
 * 方便拿去对比不同的识别模型。只存在 App 自己的目录里，只留最近 KEEP 个；导出时才复制到“下载”。
 *
 * write() 在录音线程上调用，close() 在录音线程结束后调用。
 */
class WavRecorder private constructor(private val file: File) {
    private val out = RandomAccessFile(file, "rw")
    private var dataBytes = 0L
    private var closed = false

    init {
        out.setLength(0)
        out.write(ByteArray(HEADER_SIZE))
    }

    @Synchronized
    fun write(pcm: ByteArray) {
        if (closed || dataBytes >= MAX_BYTES) return
        try {
            out.write(pcm)
            dataBytes += pcm.size
            if (dataBytes >= MAX_BYTES) {
                LogStore.log("录音", "测试录音已满 ${MAX_SECONDS / 60} 分钟，停止录制")
                close()
            }
        } catch (e: Exception) {
            LogStore.log("录音", "写入失败：${e.message}")
            close()
        }
    }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        try {
            out.seek(0)
            out.write(header(dataBytes))
            out.close()
            LogStore.log("录音", "测试录音已保存：${file.name}（${dataBytes / SAMPLE_RATE / 2} 秒）")
        } catch (e: Exception) {
            LogStore.log("录音", "保存失败：${e.message}")
        }
    }

    companion object {
        private const val SAMPLE_RATE = 16000
        const val MAX_SECONDS = 300
        private const val MAX_BYTES = MAX_SECONDS * SAMPLE_RATE * 2L
        private const val HEADER_SIZE = 44
        private const val KEEP = 2

        private fun dir(context: Context) = File(context.filesDir, "recordings")

        fun start(context: Context): WavRecorder? = try {
            val d = dir(context).apply { mkdirs() }
            d.listFiles()?.sortedByDescending { it.lastModified() }?.drop(KEEP - 1)?.forEach { it.delete() }
            val name = "livesub-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".wav"
            WavRecorder(File(d, name)).also { LogStore.log("录音", "开始保存测试录音（最多 ${MAX_SECONDS / 60} 分钟）") }
        } catch (e: Exception) {
            LogStore.log("录音", "无法开始测试录音：${e.message}")
            null
        }

        fun latest(context: Context): File? =
            dir(context).listFiles()?.filter { it.length() > HEADER_SIZE }?.maxByOrNull { it.lastModified() }

        private fun header(dataBytes: Long): ByteArray {
            val b = java.nio.ByteBuffer.allocate(HEADER_SIZE).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            b.put("RIFF".toByteArray()).putInt((36 + dataBytes).toInt()).put("WAVE".toByteArray())
            b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
                .putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * 2).putShort(2).putShort(16)
            b.put("data".toByteArray()).putInt(dataBytes.toInt())
            return b.array()
        }
    }
}
