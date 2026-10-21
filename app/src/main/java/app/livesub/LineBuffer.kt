package app.livesub

import android.os.SystemClock

/**
 * 把模型一小段一小段返回的文字拼成“上一句 + 当前句”两行。
 * 遇到句末标点、停顿超过 2.5 秒或句子太长时换行。
 */
class LineBuffer {
    var previous: String = ""
        private set

    private val current = StringBuilder()
    private var lastAt = 0L

    val currentText: String
        get() = current.toString().trim()

    fun add(chunk: String) {
        val now = SystemClock.uptimeMillis()
        if (current.isNotEmpty() && now - lastAt > PAUSE_MS) commit()
        current.append(chunk)
        lastAt = now
        val text = current.trimEnd()
        if (text.length >= MIN_SENTENCE && text.last() in SENTENCE_ENDS) {
            commit()
        } else if (current.length > MAX_LINE) {
            commit()
        }
    }

    fun commit() {
        val text = current.toString().trim()
        if (text.isNotEmpty()) previous = text
        current.setLength(0)
    }

    fun clear() {
        previous = ""
        current.setLength(0)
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
