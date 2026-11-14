package app.livesub

import android.util.Base64
import okhttp3.WebSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * 阿里两种连接（通义千问同传、快速字幕识别）共用的声音上传：
 * 断线暂存补发、排队控制、Opus / PCM 自动选择、服务器落后多少的测量。
 *
 * send() 在录音线程上调用；其余方法可以在网络线程上调用。
 */
class AliAudioSender(private val log: (String) -> Unit) {
    /** 最多积压 4 秒：够盖住一次重连（通常 2–4 秒），又不至于让字幕晚太多。 */
    val backlog = AudioBacklog(maxChunks = 40)
    val format = AliAudioFormat(log)
    private val uplink = AudioUplink(backlog, { chunk -> format.frame(chunk) }, log)
    /** uplink 当前统计的是哪条连接（只在录音线程上访问）。 */
    private var current: WebSocket? = null

    enum class Result {
        OK,
        /** 这条连接发不动了，应该换一条。 */
        RECONNECT,
        /** Opus 看起来不行，已改回 PCM，应该换一条连接。 */
        FORMAT_FALLBACK,
    }

    /** 送一块 100 ms 的 PCM。socket 为 null 表示连接还没就绪：先存起来，连上后补发。 */
    fun send(socket: WebSocket?, pcm: ByteArray): Result {
        if (socket == null) {
            backlog.addPending(pcm)
            return Result.OK
        }
        if (socket !== current) {
            current = socket
            format.beginStream()
            uplink.reset(format.streamOpus)
        }
        format.check(pcm, uplink.healthy)?.let { reason ->
            format.fallBack(reason)
            backlog.addPending(pcm)
            return Result.FORMAT_FALLBACK
        }
        return if (uplink.send(socket, pcm)) Result.OK else Result.RECONNECT
    }

    /**
     * 服务器说这段话在它收到的声音里结束于 audioEndMs：和已经交出去的声音长度比，
     * 就是声音从手机到服务器、再被处理完一共晚了多少。silenceMs 是服务器判定说完要等的静音。
     */
    fun serverLagMs(audioEndMs: Long, silenceMs: Long): Long = uplink.streamAudioMs - audioEndMs - silenceMs

    /**
     * 建连接用的 SocketFactory：
     * - 把系统的发送缓冲限制得小一点。安卓在 Wi-Fi 下默认可能给每条连接几百 KB 到几 MB 的发送缓冲，
     *   网络慢时声音会悄悄堆在里面，App 看不到，字幕就越来越晚；缓冲小了，堆积会出现在 App 能看到的队列里，
     *   该暂缓、该换连接都能及时判断。用 Opus 时声音很小，缓冲也给得更小。
     * - 关掉 Nagle 算法：小块的声音数据立即发出，不攒着等对方确认。
     */
    fun socketFactory(): SocketFactory = SmallBufferSocketFactory {
        if (format.willUseOpus()) OPUS_SEND_BUFFER else PCM_SEND_BUFFER
    }

    fun clear() {
        backlog.clear()
    }

    fun release() {
        format.release()
    }

    companion object {
        /** Opus 每秒约 4.5 KB：8 KB 缓冲最多藏约 2 秒；离北京 300 ms 往返时仍能跑约 25 KB/s，足够。 */
        private const val OPUS_SEND_BUFFER = 8 * 1024
        /** PCM 每秒约 43 KB：32 KB 缓冲最多藏约 1 秒；300 ms 往返时仍能跑约 100 KB/s。 */
        private const val PCM_SEND_BUFFER = 32 * 1024
    }
}

/**
 * 阿里实时接口的音频上传格式：优先用 Ogg Opus 压缩（流量约为 PCM 的十分之一），
 * 服务器不接受或听不懂时自动改回 PCM。
 *
 * 文档只说接口支持 opus，没写怎么封装，所以要靠实际运行判断：
 * - 服务器报了和音频格式有关的错误 → 改回 PCM；
 * - 网络正常、连续约 20 秒声音很大，服务器却一个字都没给 → 也改回 PCM（可能是听不懂）；
 * - 服务器在 Opus 下给出过文字 → 确认可用，之后不再怀疑。
 */
class AliAudioFormat(private val log: (String) -> Unit) {
    private val encoder: OpusEncoder? = OpusEncoder.create(log)

    /** 下一次建会话时是否用 Opus。 */
    @Volatile private var wantOpus = encoder != null
    /** 当前会话用的格式（发 session.update 时定下）。 */
    @Volatile var sessionOpus = false
        private set
    @Volatile private var confirmed = false

    // 以下只在录音线程上访问
    /** 当前这条连接上发的是不是 Opus。 */
    var streamOpus = false
        private set
    private var loudChunks = 0
    private var reported = false

    /** 新连接会不会用 Opus（建连接时用来决定发送缓冲大小）。 */
    fun willUseOpus(): Boolean = wantOpus && encoder != null && !encoder.broken

    /** 发 session.update 前调用：这次会话用不用 Opus。 */
    fun decideForSession(): Boolean {
        sessionOpus = willUseOpus()
        return sessionOpus
    }

    /** 录音线程发现换了新连接时调用。 */
    fun beginStream() {
        streamOpus = sessionOpus
        loudChunks = 0
        reported = false
        encoder?.newStream()
    }

    /** 把一块 PCM 变成 input_audio_buffer.append 消息；Opus 编码器还在攒数据时返回空字符串。 */
    fun frame(pcm: ByteArray): String {
        val data = if (streamOpus) encoder?.encode(pcm) ?: ByteArray(0) else pcm
        if (data.isEmpty()) return ""
        return "{\"type\":\"input_audio_buffer.append\",\"audio\":\"" +
            Base64.encodeToString(data, Base64.NO_WRAP) + "\"}"
    }

    /**
     * 录音线程每发一块声音前调用；返回非空表示 Opus 不行，应改回 PCM 并重连（返回值是原因）。
     * healthy：网络是否跟得上。网络堵着时服务器本来就收不到声音，没有文字不能怪 Opus。
     */
    fun check(pcm: ByteArray, healthy: Boolean): String? {
        if (!streamOpus || confirmed || reported) return null
        if (encoder?.broken == true) {
            reported = true
            return "Opus 编码器出错"
        }
        if (healthy && rms(pcm) > LOUD_RMS) loudChunks++
        if (loudChunks < LOUD_CHUNKS_LIMIT) return null
        reported = true
        return "网络正常、连续约 ${LOUD_CHUNKS_LIMIT / 10} 秒有声音，服务器却没给出任何文字"
    }

    /** 服务器给出了文字：在 Opus 下说明它听得懂。 */
    fun noteText(text: String) {
        if (sessionOpus && !confirmed && text.isNotBlank()) {
            confirmed = true
            log("确认服务器能听懂 Opus 压缩的声音（上传流量约为原来的十分之一）")
        }
    }

    /** 这条错误像不像是服务器不接受 Opus。 */
    fun isFormatError(text: String): Boolean {
        if (!sessionOpus || confirmed) return false
        val t = text.lowercase()
        return listOf("opus", "audio", "format", "decode", "codec", "ogg").any { t.contains(it) }
    }

    /** 改回 PCM：之后的会话都用 PCM。 */
    fun fallBack(reason: String) {
        if (!wantOpus) return
        wantOpus = false
        log("改用未压缩的 PCM 上传（$reason）")
    }

    fun release() {
        encoder?.release()
    }

    private fun rms(pcm: ByteArray): Double {
        var sumSq = 0.0
        var i = 0
        while (i + 1 < pcm.size) {
            val s = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toDouble()
            sumSq += s * s
            i += 2
        }
        return Math.sqrt(sumSq / (pcm.size / 2).coerceAtLeast(1))
    }

    companion object {
        private const val LOUD_RMS = 600.0
        private const val LOUD_CHUNKS_LIMIT = 200
    }
}

/** 建出来的 socket 发送缓冲较小、关掉 Nagle。OkHttp 只调用无参的 createSocket()，再自己连接。 */
private class SmallBufferSocketFactory(private val sendBuffer: () -> Int) : SocketFactory() {
    private val base = SocketFactory.getDefault()

    override fun createSocket(): Socket = base.createSocket().also { configure(it) }

    override fun createSocket(host: String?, port: Int): Socket =
        createSocket().also { it.connect(InetSocketAddress(host, port)) }

    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        createSocket().also {
            it.bind(InetSocketAddress(localHost, localPort))
            it.connect(InetSocketAddress(host, port))
        }

    override fun createSocket(host: InetAddress?, port: Int): Socket =
        createSocket().also { it.connect(InetSocketAddress(host, port)) }

    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        createSocket().also {
            it.bind(InetSocketAddress(localAddress, localPort))
            it.connect(InetSocketAddress(address, port))
        }

    private fun configure(socket: Socket) {
        try {
            socket.sendBufferSize = sendBuffer()
            socket.tcpNoDelay = true
        } catch (e: Exception) {
            // 设置不了就用系统默认
        }
    }
}
