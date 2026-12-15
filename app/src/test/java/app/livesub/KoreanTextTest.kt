package app.livesub

import org.junit.Assert.assertEquals
import org.junit.Test

class KoreanTextTest {
    @Test
    fun dropsKanaAndHan() {
        assertEquals("안녕하세요 여러분", KoreanText.dropKana("안녕하세요 ありがとう 여러분"))
        assertEquals("안녕 여러분", KoreanText.dropHan("안녕 中文 여러분"))
    }

    @Test
    fun fixSpacingLeavesNonKoreanAlone() {
        assertEquals("今天 天气", KoreanText.fixSpacing("今天 天气"))
        assertEquals("hello  world", KoreanText.fixSpacing("hello  world"))
    }
}
