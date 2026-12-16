package app.livesub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlossaryTest {
    @Test
    fun parsesLinesCommentsAndFullWidthEquals() {
        val g = Glossary.parse(
            """
            # comment
            은혁 = 银赫 = Eunhyuk
            신곡 ＝ 新歌
            bad line
             = 空 = x
            """.trimIndent()
        )
        assertEquals(2, g.entries.size)
        assertEquals(mapOf("은혁" to "银赫", "신곡" to "新歌"), g.phrases("zh-Hans"))
        assertEquals(mapOf("은혁" to "Eunhyuk"), g.phrases("en"))
        assertEquals(mapOf("은혁" to "Eunhyuk"), g.phrases("da"))
    }

    @Test
    fun matchingIgnoresSpacesAndPrefersLongest() {
        val g = Glossary.parse("동해 = 东海\n이동해 = 李东海\n쏘리 쏘리 = Sorry, Sorry")
        val hits = g.matching("이동해 씨가 쏘리쏘리 불렀어요", "zh-Hant")
        assertEquals(setOf("이동해" to "李东海", "쏘리 쏘리" to "Sorry, Sorry"), hits.toSet())
        assertTrue(g.matching("   ", "zh-Hans").isEmpty())
    }

    @Test
    fun defaultGlossaryIsUsable() {
        val g = Glossary.parse(Glossary.DEFAULT)
        val zh = g.phrases("zh-Hans")
        assertEquals("银赫", zh["은혁"])
        assertEquals("E.L.F.", zh["엘프"])
        assertTrue(zh.size in 40..Glossary.MAX_PHRASES)
        // 容易和日常用语撞车的写法不放进默认表
        assertFalse(zh.containsKey("시원"))
        assertFalse(g.phrases("en").containsKey("신곡"))
    }
}
