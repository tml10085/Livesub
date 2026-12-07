package app.livesub

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 混合模式：Gemini 出蓝字，通义千问出正式译文。
 *
 * - Gemini Live Translate 大约每秒给出一小段原文和它的译文，几乎跟着说话走，原文识别也准，
 *   但译文逐段直译、偏碎；
 * - 通义千问同传一个小分句说完才出，慢 2–3 秒，但原文和译文更准、更通顺。
 *
 * 所以 Gemini 的原文和译文作为最下面蓝色的“正在说”和临时译文；通义千问的原文和译文成对显示在上面。
 * 通义千问给出一小句正式原文后，蓝字开头对应的那几段（按字数对齐，见 GeminiLiveLine）立即去掉，
 * 只留还没有正式译文的部分。
 *
 * Gemini 这一路出了无法恢复的问题时，只是少了蓝字，翻译不受影响。
 */
class GeminiHybridClient(
    geminiKey: String,
    geminiTargetLang: String,
    qwenKey: String,
    qwenModel: String,
    /** 通义千问服务地址（https://…），见 Prefs.qwenBaseUrl。 */
    qwenBaseUrl: String,
    qwenTargetLang: String,
    sourceLang: String,
    private val listener: Translator.Listener,
) : Translator {

    @Volatile private var geminiFailed = false
    private val line = GeminiLiveLine()
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "GeminiLive").apply { isDaemon = true } }
    private var quietTask: ScheduledFuture<*>? = null

    private val translator = QwenLiveClient(
        qwenKey, qwenModel, qwenBaseUrl, qwenTargetLang, sourceLang,
        object : Translator.Listener {
            override fun onStatus(text: String) = listener.onStatus(text)

            override fun onInput(text: String) {
                listener.onInput(text)
                cover(text)
            }

            override fun onInputPreview(text: String) = listener.onInputPreview(text)

            override fun onOutput(text: String) = listener.onOutput(text)

            override fun onOutputPreview(text: String) = listener.onOutputPreview(text)

            override fun onTurnComplete() = listener.onTurnComplete()

            override fun onFatal(message: String) {
                gemini.stop()
                listener.onFatal(message)
            }
        },
    )

    private val gemini = GeminiLiveClient(
        geminiKey, geminiTargetLang, sourceLang,
        object : Translator.Listener {
            // 状态栏只显示通义千问那一路的状态；Gemini 这一路写进日志就够了
            override fun onStatus(text: String) = LogStore.log("蓝字", "Gemini 状态：$text")

            override fun onInput(text: String) {
                if (geminiFailed) return
                update { line.addOriginal(text) }
            }

            override fun onOutput(text: String) {
                if (geminiFailed) return
                update { line.addTranslation(text) }
            }

            override fun onTurnComplete() {}

            override fun onFatal(message: String) {
                geminiFailed = true
                LogStore.log("蓝字", "Gemini 停用，只显示通义千问的字幕：$message")
                synchronized(line) { line.clear() }
                listener.onLiveTranslation("")
                listener.onLive("", true)
            }
        },
    )

    /** 改动蓝字内容，然后显示；一段时间没有新内容就算这一段说完了。 */
    private fun update(change: () -> Unit) {
        synchronized(line) {
            change()
            show(done = false)
            quietTask?.cancel(false)
            quietTask = timer.schedule({ finishSegment() }, QUIET_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun finishSegment() {
        synchronized(line) {
            if (line.isEmpty()) return
            show(done = true)
            line.endSegment()
        }
    }

    /** 通义千问给出了正式原文：蓝字开头对应的部分去掉。 */
    private fun cover(formal: String) {
        if (geminiFailed) return
        synchronized(line) {
            if (line.cover(formal)) show(done = false)
        }
    }

    private fun show(done: Boolean) {
        listener.onLive(line.original(), done)
        listener.onLiveTranslation(line.translation())
    }

    override fun start() {
        translator.start()
        gemini.start()
    }

    override fun sendAudio(pcm: ByteArray) {
        translator.sendAudio(pcm)
        if (!geminiFailed) gemini.sendAudio(pcm)
    }

    override fun stop() {
        translator.stop()
        gemini.stop()
        timer.shutdownNow()
    }

    companion object {
        /** Gemini 停了这么久没有新内容，就当这一段说完了。 */
        private const val QUIET_MS = 1500L
    }
}

/**
 * Gemini 的蓝字内容：一段一段的（原文, 译文）。Gemini 先给一小段原文，紧接着给它的译文，
 * 所以译文接在最近一段原文后面；同一段原文也可能没有译文，或者有几段译文。
 *
 * 通义千问给出一小句正式原文时，按字数（只数字母和数字）从开头去掉对应的几段。
 * 两边识别的是同一段声音，字数大致相同；对齐只是大致准确。
 *
 * 不是线程安全的，调用方自己加锁。
 */
class GeminiLiveLine {
    private class Piece(var original: String, var translation: String)

    private val pieces = ArrayList<Piece>()
    /** 正式原文里已经对上、但还没扣掉的字数（正式原文比蓝字长时留着，抵后面的蓝字）。 */
    private var pending = 0
    /** 上一段说完时还没被正式原文覆盖的字数：之后到的正式原文先抵掉这部分，不动新的一段。 */
    private var carry = 0

    fun addOriginal(text: String) {
        pieces.add(Piece(text, ""))
        trimOld()
    }

    fun addTranslation(text: String) {
        if (pieces.isEmpty()) pieces.add(Piece("", ""))
        pieces.last().translation += text
    }

    /** 返回 true = 显示的内容变了。 */
    fun cover(formal: String): Boolean {
        var n = letters(formal)
        if (n == 0) return false
        val paid = minOf(carry, n)
        carry -= paid
        n -= paid
        if (n == 0) return false
        pending += n
        var changed = false
        while (pieces.isNotEmpty()) {
            val first = letters(pieces[0].original)
            // 一段原文超过一半已经被覆盖，就整段去掉（连同它的译文）
            if (first > 0 && pending * 2 <= first) break
            pending = (pending - first).coerceAtLeast(0)
            pieces.removeAt(0)
            changed = true
        }
        if (pieces.isEmpty()) pending = 0
        return changed
    }

    /** 这一段说完了：没被覆盖的字数记下来，之后到的正式原文先抵掉它们。 */
    fun endSegment() {
        carry = (pieces.sumOf { letters(it.original) } - pending).coerceIn(0, MAX_CARRY)
        pending = 0
        pieces.clear()
    }

    fun clear() {
        pieces.clear()
        pending = 0
        carry = 0
    }

    fun isEmpty() = pieces.isEmpty()

    fun original(): String = pieces.joinToString("") { it.original }.trim()

    fun translation(): String = pieces.joinToString("") { it.translation }.trim()

    /** 正式译文一直没来（比如通义千问那一路断了）时，蓝字不要无限变长。 */
    private fun trimOld() {
        while (pieces.size > MAX_PIECES) pieces.removeAt(0)
    }

    private fun letters(s: String) = s.count { it.isLetterOrDigit() }

    companion object {
        private const val MAX_PIECES = 12
        private const val MAX_CARRY = 60
    }
}
