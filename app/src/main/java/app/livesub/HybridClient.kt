package app.livesub

/**
 * 通义千问 + 本地原文：通义千问同传出正式原文和译文，手机上的本地模型出蓝字。
 *
 * - 正式：通义千问同传（Qwen3.8 / 3.5）直接听声音翻译，准确、连贯，一句说完很快就出。
 * - “正在说”：本地模型（createOriginal 传 LocalAsrClient 或 SenseVoiceAsrClient）边说边出字。
 *
 * 本地识别比译文早好几秒，下一句的原文常常和上一句的译文同时出现，放在一起会让人以为它们是一对。
 * 所以分开显示：同传自己的原文（和译文同时到、一一对应，也更准）和译文成对；
 * 本地识别的文字单独作为“正在说”的一行（onLive），下面再跟一行它的临时译文（LiveTranslator，
 * 用很快的文字翻译模型反复翻译这半句），让人在一句话说完前就能看到大概意思。
 *
 * 本地识别出了无法恢复的问题时，只是少了“正在说”这一行，翻译不受影响。
 */
class HybridClient(
    apiKey: String,
    model: String,
    regionIndex: Int,
    targetLang: String,
    sourceLang: String,
    private val listener: Translator.Listener,
    /** 临时译文的目标语言（英文语言名，如 Chinese）。 */
    liveTargetLang: String,
    glossary: Glossary,
    /** 词表按哪种语言取译名（Prefs.LANG_CODES 里的代码）。 */
    glossaryLang: String,
    createOriginal: (Translator.Listener) -> Translator,
) : Translator {

    /** 流式识别这一路不可用了：不再显示“正在说”。 */
    @Volatile private var asrFailed = false

    private val translator = QwenLiveClient(
        apiKey, model, regionIndex, targetLang, sourceLang,
        object : Translator.Listener {
            override fun onStatus(text: String) = listener.onStatus(text)

            // 同传自己的原文和译文同时到、一一对应，照常显示成一对
            override fun onInput(text: String) {
                listener.onInput(text)
                coverLive(text)
            }

            override fun onInputPreview(text: String) = listener.onInputPreview(text)

            override fun onOutput(text: String) = listener.onOutput(text)

            override fun onOutputPreview(text: String) = listener.onOutputPreview(text)

            override fun onTurnComplete() = listener.onTurnComplete()

            override fun onFatal(message: String) {
                asr.stop()
                liveTranslator.stop()
                listener.onFatal(message)
            }
        },
        glossary.phrases(glossaryLang),
    )

    /** “正在说”的半句话的临时译文。 */
    private val liveTranslator = LiveTranslator.dashScope(
        apiKey, regionIndex, sourceLang, liveTargetLang, glossary, glossaryLang
    ) { text ->
        if (!asrFailed) listener.onLiveTranslation(text)
    }

    private val asr = createOriginal(
        object : Translator.Listener {
            // 状态栏只显示翻译那一路的状态；原文这一路的状态写进日志就够了
            override fun onStatus(text: String) = LogStore.log("原文", "状态：$text")

            // 本地原文比译文早出来，单独作为“正在说”显示，不和译文配对
            override fun onInput(text: String) {
                if (asrFailed) return
                if (text.isBlank()) {
                    // 这一段最后没有识别出文字（比如只是背景歌声）：把显示过的临时原文和译文收起
                    synchronized(liveTail) {
                        liveTail.onLive("", true)
                        liveTranslator.reset()
                        listener.onLiveTranslation("")
                        listener.onLive("", true)
                    }
                    return
                }
                showLive(text, true)
            }

            override fun onInputPreview(text: String) {
                if (asrFailed || text.isBlank()) return
                showLive(text, false)
            }

            override fun onOutput(text: String) {}

            override fun onTurnComplete() {}

            override fun onFatal(message: String) {
                asrFailed = true
                LogStore.log("原文", "本地原文停用，只显示通义千问的字幕：$message")
                listener.onLive("", true)
            }
        },
    )

    /** “正在说”里还没被正式译文覆盖的部分。 */
    private val liveTail = LiveTail()

    /** 流式识别更新了：只显示、只翻译还没有正式译文的那部分。 */
    private fun showLive(text: String, done: Boolean) {
        synchronized(liveTail) {
            val tail = liveTail.onLive(text, done)
            listener.onLive(tail, done)
            if (tail.isNotEmpty()) liveTranslator.update(tail, done)
        }
    }

    /** 同传给出了正式原文：“正在说”开头对应的部分已经显示在上面了，去掉它。 */
    private fun coverLive(formal: String) {
        if (asrFailed) return
        synchronized(liveTail) {
            if (!liveTail.onFormal(formal) || liveTail.isDone) return
            // 前半句的临时译文作废，剩下的后半句重新翻
            val tail = liveTail.tail()
            liveTranslator.reset()
            listener.onLiveTranslation("")
            listener.onLive(tail, false)
            if (tail.isNotEmpty()) liveTranslator.update(tail, false)
        }
    }

    override fun start() {
        translator.start()
        asr.start()
        liveTranslator.start()
    }

    override fun sendAudio(pcm: ByteArray) {
        translator.sendAudio(pcm)
        if (!asrFailed) asr.sendAudio(pcm)
    }

    override fun stop() {
        translator.stop()
        asr.stop()
        liveTranslator.stop()
    }
}
