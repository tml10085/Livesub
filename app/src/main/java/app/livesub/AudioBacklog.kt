package app.livesub

import android.os.SystemClock
import okhttp3.WebSocket

/**
 * 断线、换连接时暂存音频，连上后按顺序补发：断线只造成延迟，不丢句子。
 *
 * - pending：连接没就绪时录到的音频，等连上再发。
 * - sent：已经发出去、但服务器还没有任何回应的音频。连接卡死时这些其实没被处理，
 *   断线后放回 pending 最前面重发一遍。服务器每来一条消息，就只保留最近一小段。
 *
 * 默认最多各留 5 秒（每块 100 ms）：字幕要跟得上直播，太旧的声音补发了也没用，只会让字幕越来越晚。
 */
class AudioBacklog(
    /** 最多存多少块（每块 100 ms），再多就丢最旧的。 */
    private val maxChunks: Int = 50,
) {
    private val pending = ArrayDeque<ByteArray>()
    private val sent = ArrayDeque<Pair<Long, ByteArray>>()

    /** 因为存不下而丢掉的块数（累计），用来写日志。 */
    @Volatile var dropped = 0
        private set

    /** 连接没就绪：先存起来。 */
    @Synchronized
    fun addPending(pcm: ByteArray) {
        if (pending.size >= maxChunks) {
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

    /** 取出最早的一块；没有返回 null。 */
    @Synchronized
    fun pollPending(): ByteArray? = pending.removeFirstOrNull()

    @Synchronized
    fun pendingCount(): Int = pending.size

    /** 记下刚发出去的一块。chunk 之后不能再被修改。 */
    @Synchronized
    fun noteSent(chunk: ByteArray) {
        if (sent.size >= maxChunks) sent.removeFirst()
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
        while (pending.size > maxChunks) {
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
        private const val KEEP_AFTER_ACTIVITY_MS = 1500L
    }
}

/**
 * 往一条 WebSocket 上按网络能发出去的速度发音频：
 * - 新录的声音先排进 backlog，再按顺序交给连接；连接里最多排约 2 秒的声音，其余留在 backlog。
 *   backlog 最多存几秒（由它自己的上限决定），再多就丢最旧的：宁可丢一点旧声音，也不让字幕越拖越晚。
 * - 连续 10 秒都追不上（网速低于需要），或 20 秒一个字节都没发出，就换一条新连接。
 *
 * 不用 WebSocket 心跳判断连接死活：上传堵住时心跳排在声音后面发不出去，会把还能用的连接掐断。
 * 只在录音线程上调用。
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
    /** 从什么时候开始一直有声音没发出去（追不上）；0 表示跟得上。 */
    private var behindSince = 0L
    private var lastQueue = 0L
    private var chunks = 0L
    private var bytes = 0L
    /** 每 100 ms 的声音平均要发多少字节（PCM 约 4.3 KB，Opus 约 0.4 KB）。每条连接按实际重新统计。 */
    private var bytesPerChunk = PCM_BYTES_PER_CHUNK
    /**
     * bytesPerChunk 的下限：正常说话时每块的大小。静音时 Opus 数据很小，长时间静音会把平均值拉得很低
     * （实测 4 分钟静音后只剩一半），允许排队的量跟着变小，一开始说话就容易被误判为“追不上”。
     */
    private var minBytesPerChunk = PCM_BYTES_PER_CHUNK

    /** 这条连接上已经交出去的声音有多长（毫秒）。服务器回报的时间点和它比，就知道服务器落后多少。 */
    @Volatile var streamAudioMs = 0L
        private set

    // 每 10 秒写一行日志用的统计
    private var windowStart = 0L
    private var windowWritten = 0L
    private var maxQueue = 0L
    private var behindTicks = 0
    private var droppedAtWindow = 0

    /** 换了新连接时调用。opus：这条连接用不用 Opus（决定每块声音大概多大）。 */
    fun reset(opus: Boolean) {
        enqueued = 0
        lastWritten = 0
        lastProgressAt = 0
        behindSince = 0
        lastQueue = 0
        chunks = 0
        bytes = 0
        bytesPerChunk = if (opus) OPUS_BYTES_PER_CHUNK else PCM_BYTES_PER_CHUNK
        // 取默认估计的九成：实际每块常比默认估计略小，下限只用来挡住静音把平均值拉低一大截
        minBytesPerChunk = bytesPerChunk * 0.9
        streamAudioMs = 0
        windowStart = 0
        windowWritten = 0
        maxQueue = 0
        behindTicks = 0
    }

    /** 网络跟得上：没有积压，连接里排队也不多。 */
    val healthy: Boolean
        get() = behindSince == 0L && lastQueue <= bytesPerChunk * LOW_CHUNKS

    /** 发一块音频。返回 false 表示这条连接发不动了，应该断开重连。 */
    fun send(socket: WebSocket, pcm: ByteArray): Boolean {
        val now = SystemClock.elapsedRealtime()
        val queue = socket.queueSize()
        val written = enqueued - queue
        if (lastProgressAt == 0L || queue == 0L || written > lastWritten) lastProgressAt = now
        lastWritten = written
        lastQueue = queue
        if (queue > maxQueue) maxQueue = queue
        if (now - lastProgressAt > STALL_MS) {
            log("上行卡死：${STALL_MS / 1000} 秒没有发出任何数据（排队 ${queue / 1024} KB），换一条新连接")
            return false
        }

        // 连接里排的不到约 2 秒，就按顺序把积压的声音交出去。先发旧的腾出位置，再排新的，免得白白挤掉一块
        var queued = queue.toDouble()
        val high = bytesPerChunk * HIGH_CHUNKS
        var closed = false
        fun flush() {
            while (queued < high && !closed) {
                val chunk = backlog.pollPending() ?: break
                val n = write(socket, chunk)
                if (n < 0) closed = true else queued += n
            }
        }
        flush()
        backlog.addPending(pcm)
        flush()
        if (closed) {
            // 连接已经关了（或发送队列满了）：发不出去的那块记在 sent 里，换连接后重发
            log("上行：连接不再接受数据（排队 ${queue / 1024} KB），换一条新连接")
            return false
        }

        if (backlog.pendingCount() > 0) {
            if (behindSince == 0L) behindSince = now
            behindTicks++
            if (now - behindSince > BEHIND_RECONNECT_MS) {
                log("上行太慢：连续 ${BEHIND_RECONNECT_MS / 1000} 秒追不上（排队 ${queue / 1024} KB），换一条新连接")
                return false
            }
        } else {
            behindSince = 0
        }
        logWindow(now, written)
        return true
    }

    /** 发一块，返回发出的字节数；连接不再接受数据（已关闭或发送队列满）返回 -1。 */
    private fun write(socket: WebSocket, chunk: ByteArray): Int {
        val message = frame(chunk)
        if (message.isNotEmpty()) {
            if (!socket.send(message)) {
                // 没发出去也记进 sent：断线后 requeueSent 会把它放回去重发
                backlog.noteSent(chunk)
                return -1
            }
            enqueued += message.length
            bytes += message.length
        }
        chunks++
        if (chunks >= 20) bytesPerChunk = maxOf(bytes.toDouble() / chunks, minBytesPerChunk)
        streamAudioMs += chunk.size / BYTES_PER_MS
        backlog.noteSent(chunk)
        return message.length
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
                "，追不上 ${behindTicks / 10.0} 秒，丢弃 ${dropped / 10.0} 秒"
        )
        windowStart = now
        windowWritten = written
        maxQueue = 0
        behindTicks = 0
        droppedAtWindow = backlog.dropped
    }

    companion object {
        /** 连接里最多排约 2 秒的声音；排队不到约 1 秒算网络跟得上。 */
        private const val HIGH_CHUNKS = 20
        private const val LOW_CHUNKS = 10
        private const val BEHIND_RECONNECT_MS = 10_000L
        private const val STALL_MS = 20_000L
        private const val LOG_EVERY_MS = 10_000L
        private const val PCM_BYTES_PER_CHUNK = 4400.0
        private const val OPUS_BYTES_PER_CHUNK = 450.0
        /** 16 kHz、16 bit 单声道：每毫秒 32 字节。 */
        private const val BYTES_PER_MS = 32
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
