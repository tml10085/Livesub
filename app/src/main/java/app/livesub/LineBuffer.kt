package app.livesub

import android.os.SystemClock

/**
 * 把模型一小段一小段返回的文字拼成“上一句 + 当前句”两行。
 * 遇到句末标点、停顿超过 2.5 秒或句子太长时换行。
 *
 * preview 是还没确认、之后可能被改掉的文字（Qwen 会发），只临时接在当前句后面显示，
 * 每次收到新的确认文字或换行时清空。
 */
class LineBuffer {
    var previous: String = ""
        private set

    private val current = StringBuilder()
    private var preview = ""
    private var lastAt = 0L

    /** 当前句：已确认的文字 + 临时文字。 */
    val currentText: String
        get() = (current.toString() + preview).trim()

    fun add(chunk: String) {
        val now = SystemClock.uptimeMillis()
        if (current.isNotEmpty() && now - lastAt > PAUSE_MS) commit()
        preview = ""
        current.append(chunk)
        lastAt = now
        val text = current.trimEnd()
        if (text.length >= MIN_SENTENCE && text.last() in SENTENCE_ENDS) {
            commit()
        } else if (current.length > MAX_LINE) {
            commit()
        }
    }

    fun setPreview(text: String) {
        val now = SystemClock.uptimeMillis()
        if (text.isNotEmpty() && current.isNotEmpty() && now - lastAt > PAUSE_MS) commit()
        preview = text
        if (text.isNotEmpty()) lastAt = now
    }

    fun commit() {
        val text = current.toString().trim()
        if (text.isNotEmpty()) previous = text
        current.setLength(0)
        // 临时文字不在这里清：它属于还在说的下一句，由 add / setPreview 负责更新
    }

    fun clear() {
        previous = ""
        current.setLength(0)
        preview = ""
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
