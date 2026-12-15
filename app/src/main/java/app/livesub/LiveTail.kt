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
        return text.substring(skipRestOfWord(text, i)).trim()
    }

    private fun letters(s: String): Int = s.count { it.isLetterOrDigit() }

    companion object {
        private const val MAX_CARRY = 60

        /**
         * 对齐切在一个词的中间时，把这个词剩下的部分（和紧跟的标点）也跳过：它多半属于已经翻完的那半句。
         * 只对用空格分词的文字（韩文、英文等）这样做；汉字、假名、泰文等不用空格分词，每个字本身就是边界，
         * 一直跳到空格的话会把后半句整个吞掉。
         */
        fun skipRestOfWord(s: String, from: Int): Int {
            var i = from
            while (i < s.length && !s[i].isWhitespace() && !(s[i].isLetterOrDigit() && unspaced(s[i]))) i++
            // 跳到下一个字之前：开头的标点、空格不要
            while (i < s.length && !s[i].isLetterOrDigit()) i++
            return i
        }

        private val UNSPACED = setOf(
            Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA,
            Character.UnicodeScript.THAI, Character.UnicodeScript.LAO, Character.UnicodeScript.KHMER,
            Character.UnicodeScript.MYANMAR, Character.UnicodeScript.TIBETAN,
        )

        private fun unspaced(c: Char): Boolean = Character.UnicodeScript.of(c.code) in UNSPACED
    }
}
