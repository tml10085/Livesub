package app.livesub

import java.io.ByteArrayOutputStream

/**
 * 把 Opus 数据包封装成 Ogg Opus 流（RFC 7845）。
 *
 * 用法：每条新连接先发 headers()，之后每 100 ms 把编码出来的几个包交给 page() 打成一页发出去。
 * 同一条连接上依次发出的所有字节拼起来，就是一个完整、合法的 .opus 文件。
 *
 * 这里不依赖安卓，可以在电脑上单独测试。
 */
class OggOpusWriter(
    /** 编码前的采样率（只是写进 OpusHead 供参考，Opus 解码总是 48 kHz）。 */
    private val inputSampleRate: Int,
    /** 解码时开头要丢掉的样本数（48 kHz），由编码器给出；libopus 通常是 312。 */
    private val preSkip: Int,
    private val serial: Int,
) {
    private var sequence = 0
    private var granule = 0L

    /** 两页文件头：OpusHead 和 OpusTags。 */
    fun headers(): ByteArray {
        val head = ByteArrayOutputStream()
        head.write("OpusHead".toByteArray(Charsets.US_ASCII))
        head.write(1) // 版本
        head.write(1) // 单声道
        writeLe(head, preSkip.toLong(), 2)
        writeLe(head, inputSampleRate.toLong(), 4)
        writeLe(head, 0, 2) // 输出增益
        head.write(0) // 声道映射方式 0：单声道 / 立体声

        val tags = ByteArrayOutputStream()
        tags.write("OpusTags".toByteArray(Charsets.US_ASCII))
        val vendor = "Livesub".toByteArray(Charsets.US_ASCII)
        writeLe(tags, vendor.size.toLong(), 4)
        tags.write(vendor)
        writeLe(tags, 0, 4) // 没有注释

        val out = ByteArrayOutputStream()
        out.write(buildPage(listOf(head.toByteArray()), FLAG_BOS, 0))
        out.write(buildPage(listOf(tags.toByteArray()), 0, 0))
        return out.toByteArray()
    }

    /** 把若干个 Opus 包打成一页（或几页，包很多时）。没有包时返回空数组。 */
    fun page(packets: List<ByteArray>): ByteArray {
        if (packets.isEmpty()) return ByteArray(0)
        val out = ByteArrayOutputStream()
        var batch = ArrayList<ByteArray>()
        var segments = 0
        for (p in packets) {
            require(p.size < 255 * 255) { "Opus 包太大：${p.size}" }
            val need = p.size / 255 + 1
            if (segments + need > 255) {
                out.write(flushAudio(batch))
                batch = ArrayList()
                segments = 0
            }
            batch.add(p)
            segments += need
        }
        out.write(flushAudio(batch))
        return out.toByteArray()
    }

    private fun flushAudio(batch: List<ByteArray>): ByteArray {
        for (p in batch) granule += opusPacketSamples48k(p)
        // granule 按规范要包含开头要丢掉的 preSkip
        return buildPage(batch, 0, granule + preSkip)
    }

    private fun buildPage(packets: List<ByteArray>, flags: Int, granulePos: Long): ByteArray {
        val lacing = ByteArrayOutputStream()
        var bodySize = 0
        for (p in packets) {
            var left = p.size
            while (left >= 255) {
                lacing.write(255)
                left -= 255
            }
            lacing.write(left)
            bodySize += p.size
        }
        val segTable = lacing.toByteArray()
        val page = ByteArrayOutputStream(27 + segTable.size + bodySize)
        page.write("OggS".toByteArray(Charsets.US_ASCII))
        page.write(0) // 版本
        page.write(flags)
        writeLe(page, granulePos, 8)
        writeLe(page, serial.toLong() and 0xFFFFFFFFL, 4)
        writeLe(page, (sequence++).toLong(), 4)
        writeLe(page, 0, 4) // CRC 先填 0
        page.write(segTable.size)
        page.write(segTable)
        for (p in packets) page.write(p)
        val bytes = page.toByteArray()
        val crc = oggCrc(bytes)
        bytes[22] = (crc and 0xFF).toByte()
        bytes[23] = ((crc ushr 8) and 0xFF).toByte()
        bytes[24] = ((crc ushr 16) and 0xFF).toByte()
        bytes[25] = ((crc ushr 24) and 0xFF).toByte()
        return bytes
    }

    companion object {
        private const val FLAG_BOS = 0x02

        private fun writeLe(out: ByteArrayOutputStream, value: Long, bytes: Int) {
            for (i in 0 until bytes) out.write(((value ushr (8 * i)) and 0xFF).toInt())
        }

        private val CRC_TABLE = IntArray(256).also { table ->
            for (i in 0 until 256) {
                var r = i shl 24
                for (j in 0 until 8) {
                    r = if (r and 0x80000000.toInt() != 0) (r shl 1) xor 0x04C11DB7 else r shl 1
                }
                table[i] = r
            }
        }

        /** Ogg 用的 CRC32（多项式 0x04C11DB7，不反转、初值 0）。 */
        fun oggCrc(data: ByteArray): Int {
            var crc = 0
            for (b in data) {
                crc = (crc shl 8) xor CRC_TABLE[((crc ushr 24) xor (b.toInt() and 0xFF)) and 0xFF]
            }
            return crc
        }

        /** 一个 Opus 包解码后有多少个样本（按 48 kHz 算），从包头 TOC 字节读出（RFC 6716 第 3.1 节）。 */
        fun opusPacketSamples48k(packet: ByteArray): Int {
            if (packet.isEmpty()) return 0
            val toc = packet[0].toInt() and 0xFF
            val config = toc ushr 3
            val frameSamples = when {
                config < 12 -> intArrayOf(480, 960, 1920, 2880)[config and 3] // SILK：10/20/40/60 ms
                config < 16 -> intArrayOf(480, 960)[config and 1] // 混合：10/20 ms
                else -> intArrayOf(120, 240, 480, 960)[config and 3] // CELT：2.5/5/10/20 ms
            }
            val frames = when (toc and 3) {
                0 -> 1
                1, 2 -> 2
                else -> if (packet.size > 1) packet[1].toInt() and 0x3F else 0
            }
            return frameSamples * frames
        }
    }
}
