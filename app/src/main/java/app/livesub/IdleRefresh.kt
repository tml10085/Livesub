package app.livesub

/**
 * 判断什么时候该趁安静换一条新连接。
 *
 * 视频暂停、长时间没人说话时，阿里的连接可能慢慢“假死”：表面还连着，数据却几乎发不出去。
 * 等到又开始说话才发现，要过十来秒才换掉，开头几句的声音就丢了（实测一次丢了约 4 秒，
 * 正式译文中断约 20 秒）。所以服务器很久没有任何消息、而当下又正好安静时，提前换一条。
 * 安静时换连接不会丢掉有用的声音。
 *
 * 只在录音线程上调用。
 */
class IdleRefresh(
    private val serverIdleMs: Long = SERVER_IDLE_MS,
    private val quietChunksNeeded: Int = QUIET_CHUNKS,
    private val quietPeak: Int = QUIET_PEAK,
) {
    private var quietChunks = 0

    /**
     * 每送一块 100 ms 的声音调用一次。
     * lastServerAt：最后一次收到服务器消息的时间；connectedAt：这条连接就绪的时间（0 = 还没就绪）。
     * 返回 true = 现在换。
     */
    fun check(now: Long, pcm: ByteArray, lastServerAt: Long, connectedAt: Long): Boolean {
        quietChunks = if (peak(pcm) < quietPeak) quietChunks + 1 else 0
        if (connectedAt == 0L) return false
        val idleSince = maxOf(lastServerAt, connectedAt)
        if (now - idleSince < serverIdleMs) return false
        if (quietChunks < quietChunksNeeded) return false
        quietChunks = 0
        return true
    }

    private fun peak(pcm: ByteArray): Int {
        var max = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val s = (pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)
            val a = kotlin.math.abs(s.toShort().toInt())
            if (a > max) max = a
            i += 2
        }
        return max
    }

    companion object {
        /** 服务器这么久没有任何消息。 */
        const val SERVER_IDLE_MS = 90_000L
        /** 当下连续安静 2 秒。 */
        private const val QUIET_CHUNKS = 20
        /** 峰值低于这个算安静（满量程 32767）。 */
        private const val QUIET_PEAK = 500
    }
}
