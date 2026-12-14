package com.skeuo.music.util

import com.skeuo.music.api.Playlist
import com.skeuo.music.api.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 纯本地曲库的纯函数：不碰 Android 环境，也不需要 Robolectric */
class LocalLibraryTest {

    private fun entry(
        uri: String, album: String = "专辑", year: String = "",
        trackNo: Int = 0, discNo: Int = 0, key: String = "$album|歌手",
        id: Long = 0, neteaseId: Long = 0, name: String = "歌曲"
    ) = LocalLibrary.Entry(
        id = id, uri = uri, name = name, artist = "歌手", album = album,
        albumArtist = "歌手", year = year, trackNo = trackNo, discNo = discNo,
        duration = 200_000L, cover = "", neteaseId = neteaseId,
        lyrics = "", albumKey = key, ext = "flac"
    )

    @Test fun normalize_stripsBracketsAndFullWidth() {
        assertEquals("鼓楼", LocalLibrary.normalizeText("鼓楼 (Live)"))
        assertEquals("鼓楼", LocalLibrary.normalizeText("鼓楼（Live版）"))
        assertEquals("abc 123", LocalLibrary.normalizeText("ＡＢＣ　１２３"))
        assertEquals("a b", LocalLibrary.normalizeText("A - B"))
    }

    @Test fun yearOf_takesFirstFourDigits() {
        assertEquals("2019", LocalLibrary.yearOf("2019-05-01"))
        assertEquals("2021", LocalLibrary.yearOf("2021"))
        assertEquals("", LocalLibrary.yearOf("未知"))
    }

    @Test fun albumKey_fallsBackToFolder() {
        assertEquals("未知专辑|", LocalLibrary.albumKeyOf("", "", ""))
        assertEquals("my album|artist", LocalLibrary.albumKeyOf("My Album!", "Artist", ""))
        assertEquals("文件夹|", LocalLibrary.albumKeyOf("", "", "文件夹"))
    }

    @Test fun merge_reusesIdsAndKeepsMatches() {
        val old = listOf(entry("a", id = LocalLibrary.ID_BASE + 1, neteaseId = 123L))
        val fresh = listOf(entry("a"), entry("b"), entry("b"))
        val (out, next) = LocalLibrary.merge(fresh, old, LocalLibrary.ID_BASE + 10)
        assertEquals(2, out.size)                       // 同一 uri 只留一条
        assertEquals(LocalLibrary.ID_BASE + 1, out[0].id)
        assertEquals(123L, out[0].neteaseId)            // 已匹配的网易云 id 不被重扫抹掉
        assertEquals(LocalLibrary.ID_BASE + 10, out[1].id)
        assertEquals(LocalLibrary.ID_BASE + 11, next)
    }

    @Test fun aggregate_sortsByYearDescAndTrackNo() {
        val list = listOf(
            entry("a1", album = "旧", year = "2019", trackNo = 2, key = "旧|"),
            entry("b1", album = "新", year = "2021", trackNo = 1, key = "新|"),
            entry("c1", album = "无年份", year = "", key = "无年份|"),
            entry("a2", album = "旧", year = "2019", trackNo = 1, key = "旧|")
        )
        val albums = LocalLibrary.aggregate(list)
        assertEquals(listOf("新", "旧", "无年份"), albums.map { it.name })
        assertEquals(2, albums[1].songs.size)
        assertEquals("歌曲", albums[1].songs[0].name)
        assertTrue(albums[1].songs[0].trackNo <= albums[1].songs[1].trackNo)
        // 专辑 id 不能落进歌曲 id 段，也不能是负数（多处把 id<=0 当无效哨兵）
        assertTrue(albums.all { it.id > 0 && it.id < LocalLibrary.ID_BASE })
    }

    @Test fun aggregate_songsAreLocalAndCarryAlbumKey() {
        val albums = LocalLibrary.aggregate(listOf(entry("content://x/1.flac", key = "k|")))
        val s = albums[0].songs[0]
        assertTrue(s.isLocal)
        assertEquals("content://x/1.flac", s.localUri)
        assertEquals("k|", s.albumKey)
        assertEquals(3, s.maxLevel)
    }

    @Test fun pickBest_scoresNameArtistDuration() {
        val target = Song(1, "鼓楼", "赵雷", duration = 300_000)
        val cands = listOf(
            Song(100, "鼓楼 (Live)", "赵雷", duration = 301_000),
            Song(101, "另一首歌", "别人", duration = 100_000)
        )
        assertEquals(100L, LocalLibrary.pickBest(target, cands))
        assertEquals(0L, LocalLibrary.pickBest(target, listOf(Song(102, "无关", "别人"))))
        assertEquals(0L, LocalLibrary.pickBest(target, emptyList()))
    }

    @Test fun onlineSongIsNotLocal() {
        assertFalse(Song(1, "鼓楼", "赵雷").isLocal)
        assertTrue(Song(1, "鼓楼", "赵雷", localUri = "content://x").isLocal)
        assertEquals("", Playlist(1, "歌单", "", 3).year)
    }
}
