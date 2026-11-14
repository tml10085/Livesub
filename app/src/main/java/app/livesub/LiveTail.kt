package app.livesub

/**
 * 算出“正在说”里还没被正式译文覆盖的部分。
 *
 * 流式识别的一段话常常比同传的一个小分句长：前半句的正式原文和译文已经显示在上面了，
 * 蓝字还从这一段的开头显示，就会重复。两路识别的是同一段声音，字数大致相同，
 * 所以按字数对齐：正式原文出了多少个字，就把“正在说”开头的这么多字去掉。
 * 两边的文字不完全一样（各有错字、漏字），对齐只是大致准确。
 *
 * 不是线程安全的，调用方自己加锁。
 */
class LiveTail {
    private var text = ""
    private var done = false
    /** 当前这一段开头已经被正式译文覆盖的字数（只数字母和数字，不数空格标点）。 */
    private var covered = 0
    /** 上一段说完时还没被覆盖的字数：之后到的正式原文先抵掉这部分，再算到新的一段头上。 */
    private var carry = 0

    /** 流式识别更新了（text 是这一段到目前为止的全文）。返回现在该显示的部分。 */
    fun onLive(newText: String, isDone: Boolean): String {
        if (done) {
            // 上一段已经说完，这是新的一段
            carry = (letters(text) - covered).coerceIn(0, MAX_CARRY)
            covered = 0
        }
        text = newText.trim()
        done = isDone
        return tail()
    }

    /** 同传给出了一小块正式原文。返回 true = 该显示的部分变了。 */
    fun onFormal(chunk: String): Boolean {
        var n = letters(chunk)
        if (n == 0) return false
        val paid = minOf(carry, n)
        carry -= paid
        n -= paid
        if (n == 0) return false
        val before = covered
        covered = (covered + n).coerceAtMost(letters(text))
        return covered != before
    }

    val isDone: Boolean get() = done

    /** 去掉开头已覆盖的字之后剩下的部分；从下一个词的开头算起。 */
    fun tail(): String {
        if (covered == 0) return text
        var seen = 0
        var i = 0
        while (i < text.length && seen < covered) {
            if (text[i].isLetterOrDigit()) seen++
            i++
        }
        // 覆盖到一个词的中间时，把这个词剩下的部分也去掉（它多半属于已经翻完的那半句）
        while (i < text.length && !text[i].isWhitespace()) i++
        return text.substring(i).trim()
    }

    private fun letters(s: String): Int = s.count { it.isLetterOrDigit() }

    companion object {
        private const val MAX_CARRY = 60
    }
}
