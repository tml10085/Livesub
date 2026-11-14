package app.livesub

/**
 * 混合模式：通义千问同传 + 实时原文，两路同时进行，取各自的长处。
 *
 * - 译文：通义千问同传（Qwen3.8 / 3.5）直接听声音翻译，准确、连贯，一句说完很快就出。
 * - 原文：流式识别边说边出字，说话的同时就能看到在说什么。可以是阿里云的
 *   qwen3-asr-flash-realtime（默认），也可以是手机上的本地模型（createOriginal 传 LocalAsrClient）。
 *   同传自己也会返回原文，但要等一句翻译完才和译文一起出来，所以不用它的。
 *
 * 原文这一路出了无法恢复的问题时，改用同传自己的原文，翻译不受影响。
 */
class HybridClient(
    apiKey: String,
    model: String,
    regionIndex: Int,
    targetLang: String,
    sourceLang: String,
    private val listener: Translator.Listener,
    createOriginal: (Translator.Listener) -> Translator = { l -> QwenAsrClient(apiKey, regionIndex, sourceLang, l) },
) : Translator {

    /** 原文这一路不可用了：改用同传自己的原文。 */
    @Volatile private var asrFailed = false

    private val translator = QwenLiveClient(
        apiKey, model, regionIndex, targetLang, sourceLang,
        object : Translator.Listener {
            override fun onStatus(text: String) = listener.onStatus(text)

            override fun onInput(text: String) {
                if (asrFailed) listener.onInput(text)
            }

            override fun onInputPreview(text: String) {
                if (asrFailed) listener.onInputPreview(text)
            }

            override fun onOutput(text: String) = listener.onOutput(text)

            override fun onOutputPreview(text: String) = listener.onOutputPreview(text)

            override fun onTurnComplete() = listener.onTurnComplete()

            override fun onFatal(message: String) {
                asr.stop()
                listener.onFatal(message)
            }
        },
    )

    private val asr = createOriginal(
        object : Translator.Listener {
            // 状态栏只显示翻译那一路的状态；原文这一路的状态写进日志就够了
            override fun onStatus(text: String) = LogStore.log("原文", "状态：$text")

            override fun onInput(text: String) {
                if (!asrFailed) listener.onInput(text)
            }

            override fun onInputPreview(text: String) {
                if (!asrFailed) listener.onInputPreview(text)
            }

            override fun onOutput(text: String) {}

            override fun onTurnComplete() {}

            override fun onFatal(message: String) {
                asrFailed = true
                LogStore.log("原文", "实时原文停用，改用通义千问自己的原文：$message")
                listener.onInputPreview("")
            }
        },
    )

    override fun start() {
        translator.start()
        asr.start()
    }

    override fun sendAudio(pcm: ByteArray) {
        translator.sendAudio(pcm)
        if (!asrFailed) asr.sendAudio(pcm)
    }

    override fun stop() {
        translator.stop()
        asr.stop()
    }
}
