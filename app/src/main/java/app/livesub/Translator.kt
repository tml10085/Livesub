package app.livesub

/** 同声传译服务（Gemini、Qwen）的共同接口。 */
interface Translator {
    fun start()

    /**
     * 由录音线程调用，pcm 为 100 ms 的 16 kHz 单声道小端 PCM。
     * pcm 这块内存会被录音线程反复使用：要留到以后用的话必须先复制。
     */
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

        /**
         * “正在说”的原文：比译文早出来、和当前显示的译文不一定是同一句，要和成对的原文、译文分开显示。
         * 每次给出这一段到目前为止的全部文字；done 表示这一段说完了。只有混合模式会发。
         */
        fun onLive(text: String, done: Boolean) {}

        /** “正在说”那半句的临时译文，会被反复更新；空字符串 = 收起。 */
        fun onLiveTranslation(text: String) {}

        /** 一句话翻译完了。 */
        fun onTurnComplete()

        fun onFatal(message: String)
    }
}
