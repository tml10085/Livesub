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
 * 最多各留 15 秒（每块 100 ms）。
 */
class AudioBacklog {
    private val pending = ArrayDeque<ByteArray>()
    private val sent = ArrayDeque<Pair<Long, ByteArray>>()

    /** 连接没就绪：先存起来。 */
    @Synchronized
    fun addPending(pcm: ByteArray) {
        if (pending.size >= MAX_CHUNKS) pending.removeFirst()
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
        while (pending.size > MAX_CHUNKS) pending.removeFirst()
        return n
    }

    @Synchronized
    fun clear() {
        pending.clear()
        sent.clear()
    }

    companion object {
        private const val MAX_CHUNKS = 150
        private const val KEEP_AFTER_ACTIVITY_MS = 1500L
    }
}

/**
 * 往一条 WebSocket 上发音频，并盯着“排队还没发出去的数据量”：
 * - 网络慢、发不动时（排队超过约 7 秒的量），新录的音频先放进 backlog，等排队降下来再补发，
 *   不让排队无限变长；backlog 满了才丢最旧的。
 * - 连续很久一个字节都没发出去，才认为连接真的卡死，让调用方断开重连。
 *
 * 阿里的服务器经常不回 WebSocket 心跳，所以不能靠心跳判断连接死活（会把正常的连接掐断），
 * 改用这个办法。只在录音线程上调用。
 */
class AudioUplink(
    private val backlog: AudioBacklog,
    /** 把一块 PCM 包成要发的文本消息。 */
    private val frame: (ByteArray) -> String,
    private val log: (String) -> Unit,
) {
    private var enqueued = 0L
    private var lastWritten = 0L
    private var lastProgressAt = 0L
    private var holding = false
    private var maxQueue = 0L
    private var held = 0
    private var lastLogAt = 0L

    /** 换了新连接时调用。 */
    fun reset() {
        enqueued = 0
        lastWritten = 0
        lastProgressAt = 0
        holding = false
        maxQueue = 0
        held = 0
    }

    /** 发一块音频。返回 false 表示连接卡死，应该断开重连。 */
    fun send(socket: WebSocket, pcm: ByteArray): Boolean {
        val now = SystemClock.elapsedRealtime()
        val queue = socket.queueSize()
        val written = enqueued - queue
        if (lastProgressAt == 0L || queue == 0L || written > lastWritten) lastProgressAt = now
        lastWritten = written
        if (queue > maxQueue) maxQueue = queue
        if (now - lastProgressAt > STALL_MS) {
            log("上行卡死：${STALL_MS / 1000} 秒没有发出任何数据（排队 ${queue / 1024} KB），断开重连")
            return false
        }
        if (holding) {
            if (queue <= LOW_BYTES) holding = false
        } else if (queue >= HIGH_BYTES) {
            holding = true
        }
        if (holding) {
            backlog.addPending(pcm)
            held++
        } else {
            for (old in backlog.takePending()) write(socket, old)
            write(socket, pcm.copyOf())
        }
        if (now - lastLogAt >= LOG_EVERY_MS) {
            // 排队一直接近 0 说明网络跟得上；经常很大说明上传速度不够
            if (lastLogAt != 0L) {
                log("上行：最近 10 秒排队最多 ${maxQueue / 1024} KB，因网络慢暂缓发送 ${held / 10.0} 秒音频")
            }
            lastLogAt = now
            maxQueue = 0
            held = 0
        }
        return true
    }

    private fun write(socket: WebSocket, chunk: ByteArray) {
        val message = frame(chunk)
        socket.send(message)
        enqueued += message.length
        backlog.noteSent(chunk)
    }

    companion object {
        /** 排队超过这么多（约 7 秒的音频）就暂缓发送，降到 LOW 以下再继续。 */
        private const val HIGH_BYTES = 300L * 1024
        private const val LOW_BYTES = 40L * 1024
        private const val STALL_MS = 40_000L
        private const val LOG_EVERY_MS = 10_000L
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
