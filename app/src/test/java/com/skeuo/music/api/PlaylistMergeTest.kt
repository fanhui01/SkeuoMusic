package com.skeuo.music.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 歌单超过 1000 首时的补齐合并：trackIds 完整、tracks 只有首屏，
 * 缺失 id 需分批查 song/detail 并按原顺序合并。
 */
class PlaylistMergeTest {

    private fun song(id: Long) = Song(id, "歌$id", "歌手$id")

    @Test
    fun over_1000_merges_remaining_in_original_order() {
        val first = (1L..1000L).map { song(it) }
        val ids = (1L..1234L).toList()
        var chunks = 0
        val progress = ArrayList<Pair<Int, Int>>()
        val merged = mergePlaylistTracks(first, ids, onProgress = { l, t -> progress.add(l to t) }) { chunk ->
            chunks++
            assertEquals("缺失曲目只剩 234 首，应一次取完", 234, chunk.size)
            // 故意逆序返回，验证最终仍按 trackIds 顺序排列
            chunk.reversed().map { song(it) }
        }
        assertEquals(1234, merged.size)
        assertEquals(1L, merged.first().id)
        assertEquals(1234L, merged.last().id)
        assertEquals((1L..1234L).toList(), merged.map { it.id })
        assertEquals(1, chunks)
        assertEquals(listOf(1000 to 1234, 1234 to 1234), progress)
    }

    @Test
    fun more_than_1500_missing_is_batched_in_500() {
        val first = (1L..1000L).map { song(it) }
        val ids = (1L..2600L).toList()
        val sizes = ArrayList<Int>()
        val merged = mergePlaylistTracks(first, ids, batchSize = 500) { chunk ->
            sizes.add(chunk.size)
            chunk.map { song(it) }
        }
        assertEquals(2600, merged.size)
        assertEquals(listOf(500, 500, 500, 100), sizes)
        assertEquals(ids, merged.map { it.id })
    }

    @Test
    fun failed_extra_batches_keep_first_1000() {
        val first = (1L..1000L).map { song(it) }
        val ids = (1L..1500L).toList()
        val merged = mergePlaylistTracks(first, ids) { _ -> throw RuntimeException("network down") }
        assertEquals("补齐失败不能把已有首屏也弄丢", 1000, merged.size)
        assertEquals(first.map { it.id }, merged.map { it.id })
    }

    @Test
    fun unavailable_or_duplicate_tracks_are_skipped() {
        val first = (1L..1000L).map { song(it) }
        // 1001 不存在于返回结果；其余缺失曲目正常补齐
        val ids = (1L..1000L) + listOf(1001L, 1002L, 1003L)
        val requested = ArrayList<Long>()
        val merged = mergePlaylistTracks(first, ids) { chunk ->
            requested.addAll(chunk)
            chunk.filter { it != 1001L }.map { song(it) }
        }
        assertEquals(listOf(1001L, 1002L, 1003L), requested)
        assertEquals(1002, merged.size)
        assertTrue(merged.none { it.id == 1001L })
        assertEquals(1003L, merged.last().id)
    }

    @Test
    fun ids_not_exceeding_first_page_returns_first_unchanged() {
        val first = (1L..30L).map { song(it) }
        val ids = (1L..30L).toList()
        var called = false
        val merged = mergePlaylistTracks(first, ids) { called = true; emptyList() }
        assertEquals(first, merged)
        assertTrue(!called)
    }
}
