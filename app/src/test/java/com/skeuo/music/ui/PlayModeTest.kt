package com.skeuo.music.ui

import com.skeuo.music.api.Song
import com.skeuo.music.player.Player
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 播放模式：单曲循环必须原地重播，不能跑去下一首 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlayModeTest {

    private val songs = listOf(
        Song(1L, "一", "A", "专辑", "", 1000),
        Song(2L, "二", "A", "专辑", "", 1000),
        Song(3L, "三", "A", "专辑", "", 1000)
    )

    @After
    fun reset() {
        Player.setMode(0)
    }

    @Test
    fun singleLoopStaysOnSameTrack() {
        Player.setQueue(songs)
        Player.setMode(2)
        assertEquals("单曲循环播完必须停在当前曲", Player.index, Player.nextIndexOnAuto())
        assertEquals(0, Player.nextIndexOnAuto())
    }

    @Test
    fun sequentialAdvancesAndStopsAtEnd() {
        Player.setQueue(songs)
        Player.setMode(0)
        assertEquals(1, Player.nextIndexOnAuto())

        // 只有一首时已经是最后一首 → 应停下（-1），不能循环回自己
        Player.setQueue(listOf(songs[0]))
        assertEquals(-1, Player.nextIndexOnAuto())
    }

    @Test
    fun shuffleNeverRepeatsCurrent() {
        Player.setQueue(songs)
        Player.setMode(1)
        repeat(30) {
            assertNotEquals("随机播放不应原地重播", Player.index, Player.nextIndexOnAuto())
            assertTrue(Player.nextIndexOnAuto() in songs.indices)
        }
    }
}
