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
    qwenRegionIndex: Int,
    qwenTargetLang: String,
    sourceLang: String,
    private val listener: Translator.Listener,
    /** 自定义词表（原文 → 译文），只给通义千问那一路。 */
    qwenPhrases: Map<String, String> = emptyMap(),
) : Translator {

    @Volatile private var geminiFailed = false
    private val line = GeminiLiveLine()
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "GeminiLive").apply { isDaemon = true } }
    private var quietTask: ScheduledFuture<*>? = null

    private val translator = QwenLiveClient(
        qwenKey, qwenModel, qwenRegionIndex, qwenTargetLang, sourceLang,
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
        qwenPhrases,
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
                if (geminiFailed || Filler.matches(text)) return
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
 * 通义千问给出一小句正式原文时，按字数（只数字母和数字）从开头去掉对应的部分：
 * 整段被覆盖就整段去掉；一段跨在两句之间且覆盖到了句末，就在句末切开；
 * 只覆盖了开头一部分，就去掉原文开头对应的字，译文按同样的比例在最近的标点处切掉。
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
        while (pieces.isNotEmpty() && pending > 0) {
            val piece = pieces[0]
            // 这一段跨在两句之间（“편해. 이렇게”）：覆盖到了句末，就只去掉前一句的部分，
            // 译文也去掉对应的前一句，免得已经正式显示过的半句又在蓝字里出现一次
            val end = sentenceEnd(piece.original)
            if (end > 0) {
                val before = letters(piece.original.substring(0, end))
                if (before > 0 && pending * 2 > before) {
                    piece.original = piece.original.substring(end)
                    val tEnd = sentenceEnd(piece.translation, requireMore = false)
                    if (tEnd > 0) piece.translation = piece.translation.substring(tEnd)
                    pending = (pending - before).coerceAtLeast(0)
                    changed = true
                    continue
                }
            }
            val first = letters(piece.original)
            if (first == 0 || pending >= first) {
                // 整段都被覆盖了：连同它的译文去掉
                pending = (pending - first).coerceAtLeast(0)
                pieces.removeAt(0)
                changed = true
                continue
            }
            // 只覆盖了开头一部分（Gemini 的原文常常不带标点，切不出整句）：
            // 原文去掉开头对应的字，译文按同样的比例在最近的标点处切掉
            trimFront(piece, pending, first)
            pending = 0
            if (letters(piece.original) == 0) pieces.removeAt(0)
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

    /** 去掉 piece 原文开头的 n 个字（到词尾为止），译文按比例在标点处切掉开头。first：原文原来的字数。 */
    private fun trimFront(piece: Piece, n: Int, first: Int) {
        var seen = 0
        var i = 0
        val o = piece.original
        while (i < o.length && seen < n) {
            if (o[i].isLetterOrDigit()) seen++
            i++
        }
        // 覆盖到一个词的中间时，这个词剩下的部分也去掉（中文、日文按字切，不跳）
        piece.original = o.substring(LiveTail.skipRestOfWord(o, i))

        val t = piece.translation
        val total = letters(t)
        if (total == 0) return
        val share = n.toDouble() / first
        var cut = -1
        var count = 0
        for (k in t.indices) {
            if (t[k].isLetterOrDigit()) count++
            if (t[k] in CLAUSE_ENDS && count > 0 && count.toDouble() / total <= share + SHARE_SLACK) cut = k + 1
        }
        if (cut > 0) piece.translation = t.substring(cut).trimStart()
    }

    /**
     * 第一个句末标点之后的位置；没有句末标点返回 -1。
     * requireMore：标点后面还得有字（说明这一段跨在两句之间），否则也返回 -1。
     */
    private fun sentenceEnd(s: String, requireMore: Boolean = true): Int {
        val i = s.indexOfFirst { it in SENTENCE_ENDS }
        if (i < 0) return -1
        var end = i + 1
        while (end < s.length && s[end] in SENTENCE_ENDS) end++
        if (requireMore && s.substring(end).none { it.isLetterOrDigit() }) return -1
        return end
    }

    companion object {
        private const val MAX_PIECES = 12
        private const val MAX_CARRY = 60
        private val SENTENCE_ENDS = setOf('.', '?', '!', '。', '？', '！', '…')
        /** 译文按比例切时可以切在这些标点后面（包括逗号）。 */
        private val CLAUSE_ENDS = SENTENCE_ENDS + setOf('，', ',', '；', ';')
        /** 按比例切译文时允许多切一点。 */
        private const val SHARE_SLACK = 0.15
    }
}
