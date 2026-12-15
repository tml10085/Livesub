package app.livesub

import android.content.Context

/**
 * 全本地：识别和翻译都在手机上，不联网、不用 Key。
 *
 * - SenseVoice 边说边出“正在说”（蓝字），StreamRevise 跟着出临时译文；
 * - 一段话说完（停顿或超过 12 秒），这段原文整段重新翻译一次，原文和译文成对显示在上面，
 *   同时收起蓝字。
 */
class LocalClient(
    context: Context,
    sourceLang: String,
    target: LocalTranslator.Target,
    private val listener: Translator.Listener,
    engine: LocalTranslator.Engine = LocalTranslator.llamaEngine(context),
    createAsr: (Translator.Listener) -> Translator = { l ->
        SenseVoiceAsrClient(context, LocalAsrModel.SENSEVOICE, sourceLang, l)
    },
) : Translator {

    private val lock = Object()
    /** 第几段；新的一段开始时加一。 */
    private var segment = 0
    /** 当前这一段还在说（已经出过蓝字、还没定下来）。 */
    private var segmentOpen = false
    @Volatile private var asrReady = false
    @Volatile private var mtReady = false
    @Volatile private var stopped = false
    private var failed = false

    private val translator = LocalTranslator(engine, target, object : LocalTranslator.Callback {
        override fun onReady() {
            mtReady = true
            updateStatus()
        }

        override fun onFormal(original: String, translation: String) {
            if (stopped) return
            listener.onInput(original)
            // 翻译失败或超时也要出一行译文：否则上面的原文换到了新的一句，译文还停在上一句，两行对不上
            listener.onOutput(translation.ifEmpty { tr(R.string.no_translation) })
            listener.onTurnComplete()
        }

        override fun onLive(segment: Int, translation: String) {
            synchronized(lock) {
                if (stopped || segment != this@LocalClient.segment || !segmentOpen) return
                listener.onLiveTranslation(translation)
            }
        }

        override fun onFatal(message: String) = fail(message)
    })

    private val asr = createAsr(object : Translator.Listener {
        override fun onStatus(text: String) {
            LogStore.log("原文", "状态：$text")
            if (text == tr(R.string.status_asr_ready)) {
                asrReady = true
                updateStatus()
            }
        }

        override fun onInputPreview(text: String) {
            if (text.isBlank()) return
            synchronized(lock) {
                if (stopped) return
                if (!segmentOpen) {
                    segment++
                    segmentOpen = true
                }
                listener.onLive(text.trim(), false)
                translator.live(segment, text)
            }
        }

        override fun onInput(text: String) {
            synchronized(lock) {
                if (stopped) return
                val t = text.trim()
                val seg = segment
                segmentOpen = false
                translator.endLive(seg)
                if (t.isEmpty()) {
                    // 这一段最后没有识别出文字（比如只是背景歌声）：把显示过的蓝字收起
                    listener.onLiveTranslation("")
                    listener.onLive("", true)
                    return
                }
                // 定下来的原文先留在蓝字里，正式译文出来后（通常不到 1 秒）成对显示在上面并收起蓝字
                listener.onLive(t, true)
                translator.formal(t)
            }
        }

        override fun onOutput(text: String) {}

        override fun onTurnComplete() {}

        override fun onFatal(message: String) = fail(message)
    })

    private fun updateStatus() {
        if (stopped) return
        listener.onStatus(
            when {
                // 开头的圆点表示正常聆听：悬浮窗显示绿点并自动变淡（和云端模式一样）
                asrReady && mtReady -> tr(R.string.status_listening_local)
                mtReady -> tr(R.string.status_loading_asr)
                else -> tr(R.string.status_loading_mt)
            }
        )
    }

    private fun fail(message: String) {
        // 识别和翻译可能同时出错：只报一次
        synchronized(lock) {
            if (stopped || failed) return
            failed = true
        }
        listener.onFatal(message)
    }

    override fun start() {
        listener.onStatus(tr(R.string.status_loading_local))
        translator.start()
        asr.start()
    }

    override fun sendAudio(pcm: ByteArray) {
        if (!stopped) asr.sendAudio(pcm)
    }

    override fun stop() {
        stopped = true
        asr.stop()
        translator.stop()
    }

    companion object {
        /** 目标语言（Prefs.langIndex 的顺序）：简体中文、繁體中文、English、Dansk。 */
        private val TARGETS = listOf(
            LocalTranslator.Target("中文", "Simplified Chinese", chinese = true),
            LocalTranslator.Target("繁体中文", "Traditional Chinese", chinese = true),
            LocalTranslator.Target("英语", "English", chinese = false),
            LocalTranslator.Target("丹麦语", "Danish", chinese = false),
        )

        fun target(langIndex: Int) = TARGETS[langIndex.coerceIn(TARGETS.indices)]
    }
}
