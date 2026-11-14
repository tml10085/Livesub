package app.livesub

import android.os.SystemClock

/**
 * 把模型一小段一小段返回的文字拼成“上一句 + 当前句”两行。
 * 遇到句末标点、停顿超过 2.5 秒或句子太长时换行。
 *
 * 换行是延后的：一句结束时不马上把它挪到“上一句”，而是等下一句的第一个字到了再挪。
 * 这样屏幕上一直是“上一句 + 当前句”两行，不会一到句号就缩成一行、下一句来了又变回两行。
 *
 * preview 是还没确认、之后可能被改掉的文字（Qwen 会发），只临时接在当前句后面显示，
 * 每次收到新的确认文字或换行时清空。
 *
 * punctuationBreaks = false 时不按标点换行，由外面调用 endSentence() 决定
 * （原文跟着译文一起换行时用，这样两者始终是同一句）。
 */
class LineBuffer(private val punctuationBreaks: Boolean = true) {
    var previous: String = ""
        private set

    private val current = StringBuilder()
    private var preview = ""
    private var lastAt = 0L

    /** 当前句已经结束，等下一句的第一个字到了再换行。 */
    var sentenceEnded = false
        private set

    /** 当前句：已确认的文字 + 临时文字。 */
    val currentText: String
        get() = (current.toString() + preview).trim()

    fun add(chunk: String) {
        // 句子之间的空白不算新内容，不触发换行
        if (chunk.isBlank() && (sentenceEnded || current.isEmpty())) return
        val now = SystemClock.uptimeMillis()
        if (sentenceEnded || (current.isNotEmpty() && now - lastAt > PAUSE_MS)) shift()
        preview = ""
        current.append(chunk)
        lastAt = now
        val text = current.trimEnd()
        if (punctuationBreaks && text.length >= MIN_SENTENCE && text.last() in SENTENCE_ENDS) {
            sentenceEnded = true
        } else if (current.length > MAX_LINE) {
            sentenceEnded = true
        }
    }

    fun setPreview(text: String) {
        val now = SystemClock.uptimeMillis()
        if (text.isNotEmpty() && (sentenceEnded || (current.isNotEmpty() && now - lastAt > PAUSE_MS))) shift()
        preview = text
        if (text.isNotEmpty()) lastAt = now
    }

    /** 当前句到此为止（下一句的第一个字到了再换行）。 */
    fun endSentence() {
        if (current.isNotBlank()) sentenceEnded = true
    }

    /** 把当前句挪到“上一句”。临时文字不清：它属于还在说的下一句，由 add / setPreview 负责更新。 */
    private fun shift() {
        val text = current.toString().trim()
        if (text.isNotEmpty()) previous = text
        current.setLength(0)
        sentenceEnded = false
    }

    fun clear() {
        previous = ""
        current.setLength(0)
        preview = ""
        sentenceEnded = false
    }

    /** 只要一行时用：有当前句显示当前句，否则显示上一句。 */
    fun latest(maxChars: Int): String = currentText.ifEmpty { previous }.takeLast(maxChars)

    companion object {
        private const val PAUSE_MS = 2500L
        private const val MIN_SENTENCE = 12
        private const val MAX_LINE = 90
        private val SENTENCE_ENDS = setOf('。', '！', '？', '.', '!', '?', '…')
    }
}
