package app.livesub

/**
 * 自动音量：手机媒体音量开得小时录到的声音也很小，本地模型会丢音节。
 * 跟踪最近的最大音量（约 20 秒慢慢回落），把声音放大到合适的水平；纯底噪不放大太多。
 * 只影响送进本地模型的那份数据，不影响播放的声音，也不影响上传给云端的声音。
 */
class AutoGain {
    private var envelope = INITIAL_ENVELOPE

    /** 当前放大倍数（写日志用）。 */
    var gain = 1f
        private set

    /** 把 16 位小端 PCM 转成 -1..1 的浮点数并放大，写进 out（长度必须是 pcm.size / 2）。 */
    fun apply(pcm: ByteArray, out: FloatArray) {
        val count = pcm.size / 2
        var peak = 0f
        for (i in 0 until count) {
            val s = (pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xFF)
            val v = s.toShort() / 32768f
            out[i] = v
            val a = if (v < 0) -v else v
            if (a > peak) peak = a
        }
        envelope = maxOf(peak, envelope * ENVELOPE_DECAY, MIN_ENVELOPE)
        gain = (TARGET_PEAK / envelope).coerceIn(1f, MAX_GAIN)
        if (gain > 1.05f) {
            for (i in 0 until count) out[i] = (out[i] * gain).coerceIn(-1f, 1f)
        }
    }

    companion object {
        /** 放大后的目标峰值（满量程为 1）。 */
        private const val TARGET_PEAK = 0.3f
        private const val MAX_GAIN = 30f
        /** 低于这个水平当作底噪，不再继续放大。 */
        private const val MIN_ENVELOPE = TARGET_PEAK / MAX_GAIN
        private const val INITIAL_ENVELOPE = 0.05f
        /** 每 100 ms 回落一点：约 20 秒降到三分之一。 */
        private const val ENVELOPE_DECAY = 0.9945f
    }
}
