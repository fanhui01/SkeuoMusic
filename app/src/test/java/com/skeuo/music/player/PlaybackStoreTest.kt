package com.skeuo.music.player

import androidx.test.core.app.ApplicationProvider
import com.skeuo.music.App
import com.skeuo.music.api.Song
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * 播放状态落盘（PlaybackStore）回归：
 * - JSON 编解码保留全部 Song 字段与播放进度/模式/音质；
 * - 超长队列截取含当前曲目的 200 首窗口，index 重新指向同一首歌；
 * - 损坏 / 版本不符 / 越界 / 空队列一律返回 null；
 * - 文件层 save/load/clear 往返与容错。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackStoreTest {

    private lateinit var file: File
    private lateinit var tmp: File

    @Before
    fun setUp() {
        // 触发 manifest 中声明的 App.onCreate，初始化 App.ctx
        ApplicationProvider.getApplicationContext<App>()
        file = File(App.ctx.filesDir, PlaybackStore.FILE_NAME)
        tmp = File(App.ctx.filesDir, "${PlaybackStore.FILE_NAME}.tmp")
        PlaybackStore.clear()
        file.delete()
        tmp.delete()
    }

    @After
    fun tearDown() {
        PlaybackStore.clear()
        file.delete()
        tmp.delete()
    }

    private fun fullSongs(): List<Song> = listOf(
        Song(
            id = 1001L,
            name = "晴天",
            artist = "周杰伦",
            album = "叶惠美",
            pic = "https://p1.music.126.net/a.jpg?param=300y300",
            duration = 269000L,
            albumId = 18905L,
            trackNo = 3,
            maxLevel = 2,
            reason = "超 76% 人播放",
            localUri = "content://media/external/audio/media/1",
            neteaseId = 186001L,
            year = "2003",
            albumKey = "叶惠美|周杰伦",
            localLyrics = "[00:00.00]故事的小黄花"
        ),
        Song(
            id = 1002L,
            name = "Local Track",
            artist = "Unknown",
            album = "Demo",
            pic = "",
            duration = 1234L,
            albumId = 0L,
            trackNo = 0,
            maxLevel = 0,
            reason = "",
            localUri = "/storage/emulated/0/Music/demo.flac",
            neteaseId = 0L,
            year = "",
            albumKey = "Demo|Unknown",
            localLyrics = ""
        ),
        Song(
            id = 1003L,
            name = "Emoji 🎵",
            artist = "歌手 A / 歌手 B",
            album = "专辑",
            pic = "https://example.com/p.png",
            duration = 0L,
            albumId = 7L,
            trackNo = 12,
            maxLevel = 3,
            reason = "reason",
            localUri = "",
            neteaseId = 99L,
            year = "2024",
            albumKey = "a|b",
            localLyrics = "line1\nline2"
        )
    )

    @Test
    fun encode_decode_round_trip_keeps_all_song_fields_and_playback_state() {
        val queue = fullSongs()
        val decoded = PlaybackStore.decode(
            PlaybackStore.encode(queue, index = 1, posMs = 123456, mode = 2, quality = 3)
        )
        assertNotNull(decoded)
        val snap = decoded!!
        assertEquals(queue, snap.queue)
        assertEquals(1, snap.index)
        assertEquals(123456, snap.posMs)
        assertEquals(2, snap.mode)
        assertEquals(3, snap.quality)
    }

    @Test
    fun queue_over_max_keeps_window_around_current_song_and_preserves_relative_index() {
        val queue = (1..250L).map { Song(id = it, name = "song-$it", artist = "artist") }
        val currents = listOf(0, 5, 150, 240, 249)
        for (current in currents) {
            val decoded = PlaybackStore.decode(
                PlaybackStore.encode(queue, index = current, posMs = 321, mode = 1, quality = 2)
            )
            assertNotNull("current=$current 应能解码", decoded)
            val snap = decoded!!
            assertEquals("current=$current 只保留 200 首", PlaybackStore.MAX_QUEUE, snap.queue.size)
            assertTrue("current=$current 的 index 必须落在窗口内", snap.index in snap.queue.indices)
            assertEquals("current=$current 的当前曲目不能变", queue[current], snap.queue[snap.index])

            val expectedStart = (current - PlaybackStore.MAX_QUEUE / 2)
                .coerceIn(0, queue.size - PlaybackStore.MAX_QUEUE)
            assertEquals("current=$current 的 index 应相对新窗口", current - expectedStart, snap.index)
            snap.queue.forEachIndexed { offset, song ->
                assertEquals("current=$current 窗口应连续且保持原顺序", queue[expectedStart + offset], song)
            }
            assertEquals(321, snap.posMs)
            assertEquals(1, snap.mode)
            assertEquals(2, snap.quality)
        }
    }

    @Test
    fun decode_returns_null_for_corrupt_wrong_version_bad_index_or_empty_queue() {
        val queue = fullSongs()
        val valid = PlaybackStore.encode(queue, index = 1, posMs = 500, mode = 1, quality = 2)

        assertNull("损坏 JSON", PlaybackStore.decode("{not valid json"))
        assertNull("空字符串", PlaybackStore.decode(""))
        assertNull("版本不符", PlaybackStore.decode(JSONObject(valid).put("v", 2).toString()))
        assertNull("缺少版本", PlaybackStore.decode(JSONObject(valid).remove("v").toString()))
        assertNull("缺少队列字段", PlaybackStore.decode(JSONObject(valid).remove("queue").toString()))
        assertNull("空队列", PlaybackStore.decode(PlaybackStore.encode(emptyList(), 0, 0, 0, 1)))

        assertNull("encode 时 index 越界(正)", PlaybackStore.decode(PlaybackStore.encode(queue, 3, 0, 0, 1)))
        assertNull("encode 时 index 越界(负)", PlaybackStore.decode(PlaybackStore.encode(queue, -1, 0, 0, 1)))
        assertNull("JSON index 越界", PlaybackStore.decode(JSONObject(valid).put("index", 3).toString()))
        assertNull("JSON index 为负", PlaybackStore.decode(JSONObject(valid).put("index", -1).toString()))

        assertNull(
            "队列项不是对象",
            PlaybackStore.decode(JSONObject(valid).put("queue", JSONArray().put("bad")).toString())
        )

        val missingId = JSONObject(valid)
        missingId.getJSONArray("queue").getJSONObject(0).remove("id")
        assertNull("歌曲缺少 id 视为损坏", PlaybackStore.decode(missingId.toString()))

        val missingName = JSONObject(valid)
        missingName.getJSONArray("queue").getJSONObject(0).put("name", JSONObject.NULL)
        assertNull("歌曲 name 为 null 视为损坏", PlaybackStore.decode(missingName.toString()))
    }

    @Test
    fun file_save_load_overwrite_clear_round_trip() {
        assertNull("文件不存在时 load 返回 null", PlaybackStore.load())

        val queue = fullSongs()
        val first = PlaybackStore.Snapshot(queue = queue, index = 2, posMs = 98765, mode = 2, quality = 3)
        assertTrue("保存应成功", PlaybackStore.save(first))
        assertTrue("应写入 playback.json", file.isFile && file.length() > 0L)
        assertEquals(first, PlaybackStore.load())

        val second = PlaybackStore.Snapshot(
            queue = queue.take(1),
            index = 0,
            posMs = 4321,
            mode = 1,
            quality = 0
        )
        assertTrue(
            "覆盖保存应成功",
            PlaybackStore.save(second.queue, second.index, second.posMs, second.mode, second.quality)
        )
        assertEquals("覆盖保存后应读回新快照", second, PlaybackStore.load())

        PlaybackStore.clear()
        assertFalse("clear 后文件应删除", file.exists())
        assertNull("clear 后 load 返回 null", PlaybackStore.load())
    }

    @Test
    fun file_save_persists_truncated_window_and_relative_index() {
        val queue = (1..260L).map { Song(id = it, name = "song-$it", artist = "artist") }
        val current = 200
        assertTrue(PlaybackStore.save(queue, current, 1000, 2, 1))

        val loaded = PlaybackStore.load()
        assertNotNull(loaded)
        val snap = loaded!!
        assertEquals(PlaybackStore.MAX_QUEUE, snap.queue.size)
        assertEquals(queue[current], snap.queue[snap.index])
        assertEquals(1000, snap.posMs)
        assertEquals(2, snap.mode)
        assertEquals(1, snap.quality)
    }

    @Test
    fun file_load_rejects_corrupted_wrong_version_empty_and_clear_removes_tmp() {
        file.writeText("{ broken json")
        assertNull("损坏文件返回 null", PlaybackStore.load())

        file.writeText("""{"v":2,"index":0,"queue":[{"id":1,"name":"x"}]}""")
        assertNull("版本不符文件返回 null", PlaybackStore.load())

        file.writeText("")
        assertNull("空文件返回 null", PlaybackStore.load())

        tmp.writeText("leftover")
        PlaybackStore.clear()
        assertFalse("clear 应删除主文件", file.exists())
        assertFalse("clear 应删除残留 tmp", tmp.exists())
        assertNull(PlaybackStore.load())
    }
}
