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
