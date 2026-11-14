package app.livesub

import android.media.MediaCodec
import android.media.MediaFormat
import java.io.ByteArrayOutputStream

/**
 * 用安卓自带的 Opus 编码器（安卓 10 起提供）把 16 kHz 单声道 PCM 压成 Ogg Opus。
 * 24 kbps 时每秒约 3 KB，只有原始 PCM（32 KB/s）的十分之一左右。
 *
 * 只在录音线程上调用。出错后 broken 变成 true，调用方应改回 PCM。
 */
class OpusEncoder private constructor(
    private val codec: MediaCodec,
    private val log: (String) -> Unit,
) {
    private var writer: OggOpusWriter? = null
    private var preSkip = DEFAULT_PRE_SKIP
    private var ptsUs = 0L
    private var streams = 0
    private val info = MediaCodec.BufferInfo()

    @Volatile var broken = false
        private set

    /** 换了新连接：接下来的输出从文件头开始，是一个新的 Ogg 流。 */
    fun newStream() {
        writer = null
    }

    /** 编码 100 ms 的 PCM，返回要发出去的 Ogg 字节（可能为空：编码器还没吐出数据）。 */
    fun encode(pcm: ByteArray): ByteArray {
        if (broken) return ByteArray(0)
        return try {
            val packets = ArrayList<ByteArray>()
            feed(pcm, packets)
            drain(packets)
            val out = ByteArrayOutputStream()
            var w = writer
            if (w == null) {
                w = OggOpusWriter(SAMPLE_RATE, preSkip, (System.nanoTime() xor (++streams).toLong()).toInt())
                writer = w
                out.write(w.headers())
            }
            out.write(w.page(packets))
            out.toByteArray()
        } catch (e: Exception) {
            broken = true
            log("Opus 编码出错：${e.javaClass.simpleName}: ${e.message}")
            ByteArray(0)
        }
    }

    /**
     * 把 PCM 交给编码器。输入缓冲都占满时（例如连上后一次补发几秒积压的声音），
     * 先把已经编好的取出来腾地方再等，最多等约 0.2 秒，实在不行才丢掉。
     */
    private fun feed(pcm: ByteArray, packets: MutableList<ByteArray>) {
        var offset = 0
        var waits = 0
        while (offset < pcm.size) {
            val index = codec.dequeueInputBuffer(10_000)
            if (index < 0) {
                drain(packets)
                if (++waits >= MAX_WAITS) {
                    log("Opus 编码器忙，丢掉 ${(pcm.size - offset) / 32} 毫秒声音")
                    return
                }
                continue
            }
            val buffer = codec.getInputBuffer(index) ?: return
            buffer.clear()
            val n = minOf(buffer.remaining(), pcm.size - offset)
            buffer.put(pcm, offset, n)
            codec.queueInputBuffer(index, 0, n, ptsUs, 0)
            ptsUs += n / 2 * 1_000_000L / SAMPLE_RATE
            offset += n
        }
    }

    /** 取出编码器已经编好的包，追加到 packets。 */
    private fun drain(packets: MutableList<ByteArray>) {
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
            if (index < 0) break
            val buffer = codec.getOutputBuffer(index)
            if (buffer != null && info.size > 0) {
                val bytes = ByteArray(info.size)
                buffer.position(info.offset)
                buffer.get(bytes)
                // 配置数据（含 OpusHead）不是音频包；有的编码器不打 CODEC_CONFIG 标记，所以也按开头识别
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 || looksLikeConfig(bytes)) {
                    readPreSkip(bytes)
                } else {
                    packets.add(bytes)
                }
            }
            codec.releaseOutputBuffer(index, false)
        }
    }

    private fun looksLikeConfig(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        val head = String(bytes, 0, 8, Charsets.US_ASCII)
        return head == "OpusHead" || head == "AOPUSHDR"
    }

    /** 编码器的配置数据里带着 OpusHead，从中读出开头要丢掉的样本数。 */
    private fun readPreSkip(csd: ByteArray) {
        val sig = "OpusHead".toByteArray(Charsets.US_ASCII)
        for (i in 0..csd.size - 12) {
            if ((0 until 8).all { csd[i + it] == sig[it] }) {
                preSkip = (csd[i + 10].toInt() and 0xFF) or ((csd[i + 11].toInt() and 0xFF) shl 8)
                return
            }
        }
    }

    fun release() {
        try {
            codec.stop()
        } catch (e: Exception) {
            // 忽略
        }
        try {
            codec.release()
        } catch (e: Exception) {
            // 忽略
        }
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val BIT_RATE = 24000
        private const val DEFAULT_PRE_SKIP = 312
        /** 输入缓冲满时最多等几次（每次 10 ms）。 */
        private const val MAX_WAITS = 20

        /** 手机不支持 Opus 编码时返回 null（调用方用 PCM）。 */
        fun create(log: (String) -> Unit): OpusEncoder? = try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, SAMPLE_RATE, 1)
            format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            log("Opus 编码器：${codec.name}，${BIT_RATE / 1000} kbps")
            OpusEncoder(codec, log)
        } catch (e: Exception) {
            log("这台手机不能编码 Opus（${e.javaClass.simpleName}: ${e.message}），上传原始 PCM")
            null
        }
    }
}
