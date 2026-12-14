package com.skeuo.music.player

import com.skeuo.music.util.Lrc
import com.skeuo.music.util.Yrc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 歌词选源策略。
 *
 * 真实案例（id=447926067）：lrc 35 行、yrc 31 行 → 用 yrc；
 * 但有些歌 yrc 只做了副歌，行数远少于 lrc，这时必须回退 lrc，否则主歌没词。
 */
class LyricStoreTest {

    private fun lrcOf(n: Int): List<Lrc.Line> =
        (0 until n).map { Lrc.Line(it * 1000L, "第${it}句") }

    private fun yrcOf(n: Int): List<Lrc.Line> =
        (0 until n).map { Lrc.Line(it * 1000L, "逐字${it}", listOf(Yrc.Word(it * 1000L, 500L, "逐字${it}"))) }

    @Test
    fun yrc_wins_when_it_covers_nearly_all_lines() {
        val got = LyricStore.pick(lrcOf(35), yrcOf(31))
        assertEquals(31, got.size)
        assertTrue(got[0].words.isNotEmpty())
    }

    @Test
    fun falls_back_to_lrc_when_yrc_only_has_chorus() {
        // 只有 3 行逐字，完整歌词 40 行 —— 用 yrc 会把主歌整段吞掉
        val got = LyricStore.pick(lrcOf(40), yrcOf(3))
        assertEquals(40, got.size)
        assertTrue("回退到 lrc 后不应带逐字", got[0].words.isEmpty())
    }

    @Test
    fun uses_yrc_when_lrc_is_empty() {
        assertEquals(12, LyricStore.pick(emptyList(), yrcOf(12)).size)
    }

    @Test
    fun uses_lrc_when_yrc_is_empty() {
        assertEquals(12, LyricStore.pick(lrcOf(12), emptyList()).size)
    }

    @Test
    fun pure_music_placeholder_counts_as_empty() {
        val only = listOf(Lrc.Line(5000L, "纯音乐，请欣赏"))
        assertTrue(LyricStore.pick(only, emptyList()).isEmpty())
    }

    @Test
    fun both_empty_stays_empty() {
        assertTrue(LyricStore.pick(emptyList(), emptyList()).isEmpty())
    }

    @Test
    fun blank_lines_do_not_break_the_ratio() {
        // lrc 里夹着清屏用的 [mm:ss] 空行，不能算进分母
        val withBlanks = lrcOf(30).flatMap { listOf(it, Lrc.Line(it.time + 100, "")) }
        assertEquals(30, LyricStore.pick(withBlanks, yrcOf(30)).size)
    }

    @Test
    fun now_playing_only_clears_when_song_really_changes() {
        NowPlaying.clear()
        NowPlaying.begin(1L)
        NowPlaying.lines = lrcOf(3)
        // 同一首重建输出（切 USB / 换音质）会再走一次 prepare，不能把歌词清掉
        NowPlaying.begin(1L)
        assertEquals(3, NowPlaying.lines.size)
        // 真的换歌：必须清空，否则状态栏会接着显示上一首的最后一行
        NowPlaying.begin(2L)
        assertTrue(NowPlaying.lines.isEmpty())
        assertEquals(2L, NowPlaying.songId)
        NowPlaying.clear()
    }

    @Test
    fun plain_text_spreads_evenly_over_duration() {
        val lines = LyricStore.plainTextLines("第一行\n第二行\n第三行", 9000L)
        assertEquals(3, lines.size)
        assertEquals(0L, lines[0].time)
        assertEquals(3000L, lines[1].time)
        assertEquals(6000L, lines[2].time)
        assertEquals("第二行", lines[1].text)
    }

    @Test
    fun plain_text_skips_blank_lines_and_crlf() {
        val lines = LyricStore.plainTextLines("A\r\n\r\nB\n", 0L)
        assertEquals(2, lines.size)
        assertEquals("A", lines[0].text)
        assertEquals("B", lines[1].text)
        // 没有时长时按每行 4s 兜底
        assertEquals(4000L, lines[1].time)
    }
}
