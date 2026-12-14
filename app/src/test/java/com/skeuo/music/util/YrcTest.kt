package com.skeuo.music.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 逐字歌词解析：时间、字序、脏数据都要稳 */
class YrcTest {

    @Test
    fun parsesWordTiming() {
        val raw = "[1000,900](1000,300,0)你(1300,300,0)好\n[2000,500](2000,500,0)再见"
        val lines = Yrc.parse(raw)
        assertEquals(2, lines.size)
        assertEquals(1000L, lines[0].time)
        assertEquals("你好", lines[0].text)
        assertEquals(2, lines[0].words.size)
        assertEquals(1300L, lines[0].words[1].start)
        assertEquals("再见", lines[1].text)
    }

    @Test
    fun skipsLinesWithoutWords() {
        val raw = "[1000,900]\n[2000,500](2000,500,0)有效"
        val lines = Yrc.parse(raw)
        assertEquals(1, lines.size)
        assertEquals("有效", lines[0].text)
    }

    @Test
    fun ignoresGarbage() {
        assertTrue(Yrc.parse("").isEmpty())
        assertTrue(Yrc.parse("这不是歌词").isEmpty())
        assertTrue(Yrc.parse("[abc,def](x,y,0)乱码").isEmpty())
    }

    @Test
    fun sortsByStartTime() {
        val raw = "[5000,500](5000,500,0)后\n[1000,500](1000,500,0)前"
        val lines = Yrc.parse(raw)
        assertEquals("前", lines[0].text)
        assertEquals("后", lines[1].text)
    }

    /** yrc 里的字时间是绝对值，解析不能做行内累加 */
    @Test
    fun keepsAbsoluteTimes() {
        val raw = "[10000,2000](10000,400,0)甲(10400,400,0)乙(10800,400,0)丙"
        val words = Yrc.parse(raw).first().words
        assertEquals(listOf(10000L, 10400L, 10800L), words.map { it.start })
    }

    @Test
    fun keepsParenthesesInsideLyricText() {
        // 旧正则用 [^()]*，歌词里的括号会把后半句截掉
        val raw = "[1000,900](1000,300,0)再见(1300,300,0)(Live)(1600,300,0)版"
        val line = Yrc.parse(raw).first()
        assertEquals("再见(Live)版", line.text)
        assertEquals(listOf("再见", "(Live)", "版"), line.words.map { it.text })
    }
}
