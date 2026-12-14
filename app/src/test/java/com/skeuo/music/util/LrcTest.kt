package com.skeuo.music.util

import org.junit.Assert.assertEquals
import org.junit.Test

/** LRC 解析：多时间标签、offset 元数据、排序 */
class LrcTest {

    @Test
    fun parsesLineTimes() {
        val lines = Lrc.parse("[00:01.50]第一行\n[01:02.25]第二行")
        assertEquals(1500L, lines[0].time)
        assertEquals(62250L, lines[1].time)
        assertEquals("第一行", lines[0].text)
    }

    @Test
    fun oneLineWithSeveralTagsProducesSeveralLines() {
        val lines = Lrc.parse("[00:01.00][00:10.00]副歌")
        assertEquals(2, lines.size)
        assertEquals(1000L, lines[0].time)
        assertEquals(10000L, lines[1].time)
    }

    /** 标准 LRC 的全局偏移：正数整体延后 */
    @Test
    fun appliesPositiveOffset() {
        val lines = Lrc.parse("[offset:500]\n[00:01.00]你好")
        assertEquals(1500L, lines.single().time)
    }

    @Test
    fun appliesNegativeOffsetWithoutGoingBelowZero() {
        val lines = Lrc.parse("[offset:-3000]\n[00:01.00]早")
        assertEquals(0L, lines.single().time)
    }

    @Test
    fun ignoresMetadataAndEmptyLines() {
        val lines = Lrc.parse("[ar:某歌手]\n[ti:某歌]\n\n[00:02.00]正文")
        assertEquals(1, lines.size)
        assertEquals("正文", lines.single().text)
    }
}
