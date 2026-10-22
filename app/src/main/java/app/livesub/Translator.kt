package app.livesub

/** 同声传译服务（Gemini、Qwen）的共同接口。 */
interface Translator {
    fun start()

    /** 由录音线程调用，pcm 为 100 ms 的 16 kHz 单声道小端 PCM。 */
    fun sendAudio(pcm: ByteArray)

    fun stop()

    /** 回调都在网络线程上。 */
    interface Listener {
        fun onStatus(text: String)

        /** 新确认的一段原文（只追加，不会改前面的）。 */
        fun onInput(text: String)

        /** 新确认的一段译文（只追加，不会改前面的）。 */
        fun onOutput(text: String)

        /** 还没确认、之后可能被改掉的原文（接在已确认原文后面临时显示）。 */
        fun onInputPreview(text: String) {}

        /** 还没确认、之后可能被改掉的译文。 */
        fun onOutputPreview(text: String) {}

        /** 一句话翻译完了。 */
        fun onTurnComplete()

        fun onFatal(message: String)
    }
}
