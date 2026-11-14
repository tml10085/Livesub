package app.livesub

import android.os.SystemClock
import android.util.Base64
import okhttp3.WebSocket

/**
 * 断线、换连接时暂存音频，连上后按顺序补发：断线只造成延迟，不丢句子。
 *
 * - pending：连接没就绪时录到的音频，等连上再发。
 * - sent：已经发出去、但服务器还没有任何回应的音频。连接卡死时这些其实没被处理，
 *   断线后放回 pending 最前面重发一遍。服务器每来一条消息，就只保留最近一小段。
 *
 * 最多各留 5 秒（每块 100 ms）：字幕要跟得上直播，太旧的声音补发了也没用，只会让字幕越来越晚。
 */
class AudioBacklog {
    private val pending = ArrayDeque<ByteArray>()
    private val sent = ArrayDeque<Pair<Long, ByteArray>>()

    /** 因为存不下而丢掉的块数（累计），用来写日志。 */
    @Volatile var dropped = 0
        private set

    /** 连接没就绪：先存起来。 */
    @Synchronized
    fun addPending(pcm: ByteArray) {
        if (pending.size >= MAX_CHUNKS) {
            pending.removeFirst()
            dropped++
        }
        pending.addLast(pcm.copyOf())
    }

    /** 取出所有暂存的音频（按录制顺序）。 */
    @Synchronized
    fun takePending(): List<ByteArray> {
        if (pending.isEmpty()) return emptyList()
        val list = pending.toList()
        pending.clear()
        return list
    }

    /** 记下刚发出去的一块。chunk 之后不能再被修改。 */
    @Synchronized
    fun noteSent(chunk: ByteArray) {
        if (sent.size >= MAX_CHUNKS) sent.removeFirst()
        sent.addLast(SystemClock.elapsedRealtime() to chunk)
    }

    /** 服务器有回应：说明较早的音频已经处理了，只保留最近一小段（可能还在处理）。 */
    @Synchronized
    fun noteServerActivity() {
        val cutoff = SystemClock.elapsedRealtime() - KEEP_AFTER_ACTIVITY_MS
        while (sent.isNotEmpty() && sent.first().first < cutoff) sent.removeFirst()
    }

    /** 连接意外断开：把没得到回应的音频放回去，重连后重发。返回放回了多少块。 */
    @Synchronized
    fun requeueSent(): Int {
        val n = sent.size
        for (i in sent.indices.reversed()) pending.addFirst(sent[i].second)
        sent.clear()
        while (pending.size > MAX_CHUNKS) {
            pending.removeFirst()
            dropped++
        }
        return n
    }

    @Synchronized
    fun clear() {
        pending.clear()
        sent.clear()
    }

    companion object {
        private const val MAX_CHUNKS = 50
        private const val KEEP_AFTER_ACTIVITY_MS = 1500L
    }
}

/**
 * 往一条 WebSocket 上发音频，并盯着“排队还没发出去的数据量”：
 * - 网络慢、排队超过约 3 秒的声音时，暂缓发送：新录的先放进 backlog（最多 5 秒，再多就丢最旧的），
 *   等排队降到约 1 秒以下再补发。宁可丢一点旧声音，也不让字幕越拖越晚。
 * - 连续 10 秒都排不下去（网速远低于需要），或 20 秒一个字节都没发出，就换一条新连接。
 *
 * 阿里的服务器经常不回 WebSocket 心跳，所以不能靠心跳判断连接死活（会把正常的连接掐断），
 * 改用这个办法。只在录音线程上调用。
 */
class AudioUplink(
    private val backlog: AudioBacklog,
    /** 把一块 PCM 变成要发的文本消息；返回空字符串表示这次没有要发的（例如编码器还在攒数据）。 */
    private val frame: (ByteArray) -> String,
    private val log: (String) -> Unit,
) {
    private var enqueued = 0L
    private var lastWritten = 0L
    private var lastProgressAt = 0L
    private var holdingSince = 0L
    private var chunks = 0L
    private var bytes = 0L
    /** 每 100 ms 的声音平均要发多少字节（PCM 约 4.3 KB，Opus 约 0.4 KB）。 */
    private var bytesPerChunk = 4400.0

    // 每 10 秒写一行日志用的统计
    private var windowStart = 0L
    private var windowWritten = 0L
    private var maxQueue = 0L
    private var held = 0
    private var droppedAtWindow = 0

    /** 换了新连接时调用。 */
    fun reset() {
        enqueued = 0
        lastWritten = 0
        lastProgressAt = 0
        holdingSince = 0
        windowStart = 0
        windowWritten = 0
        maxQueue = 0
        held = 0
    }

    /** 发一块音频。返回 false 表示这条连接发不动了，应该断开重连。 */
    fun send(socket: WebSocket, pcm: ByteArray): Boolean {
        val now = SystemClock.elapsedRealtime()
        val queue = socket.queueSize()
        val written = enqueued - queue
        if (lastProgressAt == 0L || queue == 0L || written > lastWritten) lastProgressAt = now
        lastWritten = written
        if (queue > maxQueue) maxQueue = queue
        if (now - lastProgressAt > STALL_MS) {
            log("上行卡死：${STALL_MS / 1000} 秒没有发出任何数据（排队 ${queue / 1024} KB），换一条新连接")
            return false
        }
        val high = (bytesPerChunk * HIGH_CHUNKS).toLong()
        val low = (bytesPerChunk * LOW_CHUNKS).toLong()
        if (holdingSince != 0L) {
            if (queue <= low) {
                holdingSince = 0
            } else if (now - holdingSince > HOLD_RECONNECT_MS) {
                log("上行太慢：连续 ${HOLD_RECONNECT_MS / 1000} 秒发不完积压的声音（排队 ${queue / 1024} KB），换一条新连接")
                return false
            }
        } else if (queue >= high) {
            holdingSince = now
        }
        if (holdingSince != 0L) {
            backlog.addPending(pcm)
            held++
        } else {
            for (old in backlog.takePending()) write(socket, old)
            write(socket, pcm.copyOf())
        }
        logWindow(now, written)
        return true
    }

    private fun write(socket: WebSocket, chunk: ByteArray) {
        val message = frame(chunk)
        if (message.isNotEmpty()) {
            socket.send(message)
            enqueued += message.length
            bytes += message.length
        }
        chunks++
        if (chunks >= 20) bytesPerChunk = bytes.toDouble() / chunks
        backlog.noteSent(chunk)
    }

    private fun logWindow(now: Long, written: Long) {
        if (windowStart == 0L) {
            windowStart = now
            windowWritten = written
            droppedAtWindow = backlog.dropped
            return
        }
        if (now - windowStart < LOG_EVERY_MS) return
        val seconds = (now - windowStart) / 1000.0
        val sentKb = (written - windowWritten) / 1024.0
        val needKb = bytesPerChunk * 10 * seconds / 1024
        val dropped = backlog.dropped - droppedAtWindow
        // 发出的量跟得上需要的量、排队接近 0，说明网络没问题；反过来就是上传速度不够
        log(
            "上行：${seconds.toInt()} 秒发出 ${"%.0f".format(sentKb)} KB（声音需要约 ${"%.0f".format(needKb)} KB）" +
                "，排队最多 ${maxQueue / 1024} KB（约 ${"%.1f".format(maxQueue / bytesPerChunk / 10)} 秒）" +
                "，暂缓 ${held / 10.0} 秒，丢弃 ${dropped / 10.0} 秒"
        )
        windowStart = now
        windowWritten = written
        maxQueue = 0
        held = 0
        droppedAtWindow = backlog.dropped
    }

    companion object {
        /** 排队超过约 3 秒的声音就暂缓发送，降到约 1 秒以下再继续。 */
        private const val HIGH_CHUNKS = 30
        private const val LOW_CHUNKS = 10
        private const val HOLD_RECONNECT_MS = 10_000L
        private const val STALL_MS = 20_000L
        private const val LOG_EVERY_MS = 10_000L
    }
}

/**
 * 阿里实时接口的音频上传格式：优先用 Ogg Opus 压缩（流量约为 PCM 的十分之一），
 * 服务器不接受或听不懂时自动改回 PCM。
 *
 * 文档只说接口支持 opus，没写怎么封装，所以要靠实际运行判断：
 * - 服务器报了和音频格式有关的错误 → 改回 PCM；
 * - 连续约 20 秒声音很大，服务器却一个字都没给 → 也改回 PCM（可能是听不懂）；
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
    private var streamOpus = false
    private var loudChunks = 0

    /** 发 session.update 前调用：这次会话用不用 Opus。 */
    fun decideForSession(): Boolean {
        sessionOpus = wantOpus && encoder != null && !encoder.broken
        return sessionOpus
    }

    /** 录音线程发现换了新连接时调用。 */
    fun beginStream() {
        streamOpus = sessionOpus
        loudChunks = 0
        encoder?.newStream()
    }

    /** 把一块 PCM 变成 input_audio_buffer.append 消息。 */
    fun frame(pcm: ByteArray): String {
        val data = if (streamOpus) encoder?.encode(pcm) ?: ByteArray(0) else pcm
        if (data.isEmpty()) return ""
        return "{\"type\":\"input_audio_buffer.append\",\"audio\":\"" +
            Base64.encodeToString(data, Base64.NO_WRAP) + "\"}"
    }

    /** 录音线程每发一块声音前调用；返回非空表示 Opus 不行，应改回 PCM 并重连（返回值是原因）。 */
    fun check(pcm: ByteArray): String? {
        if (!streamOpus || confirmed) return null
        if (encoder?.broken == true) return "Opus 编码器出错"
        var sumSq = 0.0
        var i = 0
        while (i + 1 < pcm.size) {
            val s = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toDouble()
            sumSq += s * s
            i += 2
        }
        if (Math.sqrt(sumSq / (pcm.size / 2).coerceAtLeast(1)) > LOUD_RMS) loudChunks++
        return if (loudChunks >= LOUD_CHUNKS_LIMIT) {
            "连续约 ${LOUD_CHUNKS_LIMIT / 10} 秒有声音，服务器却没给出任何文字"
        } else {
            null
        }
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

    companion object {
        private const val LOUD_RMS = 600.0
        private const val LOUD_CHUNKS_LIMIT = 200
    }
}

/**
 * 关闭连接：先礼貌地关，1.5 秒后还没关掉就强制断开。
 * 只礼貌关闭的话，服务器不回应时连接会一直挂着，报错还会写进下一次的日志。
 */
fun WebSocket.closeThenCancel(reason: String) {
    val socket = this
    try {
        socket.close(1000, reason)
    } catch (e: Exception) {
        // 忽略
    }
    Thread({
        try {
            Thread.sleep(1500)
        } catch (e: InterruptedException) {
            // 忽略
        }
        socket.cancel()
    }, "ws-cancel").apply { isDaemon = true }.start()
}
