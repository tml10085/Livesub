package app.livesub

import org.junit.Assert.assertEquals
import org.junit.Test

/** “正在说”去掉已被正式原文覆盖的开头：用空格分词的语言跳到词尾，中文、日文按字切。 */
class LiveTailTest {
    private fun tail(live: String, formal: String): String {
        val t = LiveTail()
        t.onLive(live, false)
        t.onFormal(formal)
        return t.tail()
    }

    @Test
    fun koreanSkipsRestOfWord() {
        // 正式原文覆盖到“오늘은”的中间：这个词剩下的部分也去掉
        assertEquals("날씨가 좋네요", tail("오늘은 날씨가 좋네요", "오늘"))
    }

    @Test
    fun englishSkipsRestOfWord() {
        assertEquals("is nice today", tail("The weather is nice today", "The weath"))
    }

    @Test
    fun chineseKeepsUncoveredHalf() {
        // 以前会一直跳到空格（中文没有空格）把后半句整个吞掉
        assertEquals("天气很好我们出去吧", tail("今天天气很好我们出去吧", "今天"))
    }

    @Test
    fun japaneseKeepsUncoveredHalf() {
        assertEquals("天気がいいですね", tail("今日は天気がいいですね", "今日は"))
    }

    @Test
    fun dropsPunctuationAtCut() {
        assertEquals("我们出去吧", tail("今天天气很好，我们出去吧", "今天天气很好"))
        assertEquals("오늘 뭐 해", tail("안녕하세요. 오늘 뭐 해", "안녕하세요"))
    }

    @Test
    fun geminiLineChineseKeepsUncoveredHalf() {
        val line = GeminiLiveLine()
        line.addOriginal("今天天气很好我们出去吧")
        line.addTranslation("The weather is nice today, let's go out")
        line.cover("今天天气")
        assertEquals("很好我们出去吧", line.original())
    }

    @Test
    fun geminiLineKoreanSkipsRestOfWord() {
        val line = GeminiLiveLine()
        line.addOriginal("오늘은 날씨가 좋네요")
        line.addTranslation("今天天气很好")
        line.cover("오늘")
        assertEquals("날씨가 좋네요", line.original())
    }
}
