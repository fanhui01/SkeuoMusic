package com.skeuo.music.player

import androidx.test.core.app.ApplicationProvider
import com.skeuo.music.App
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * 歌词磁盘层：断网时缓存歌也要有词。
 *
 * 这里只测存储本身（读回、损坏容错、空结果判定），不去打网络——
 * 选源策略在 [LyricStoreTest]，真正的"先磁盘后网络"顺序靠代码路径保证。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LyricDiskTest {

    private val ids = listOf(990001L, 990002L, 990003L)

    private fun file(id: Long) = File(File(App.ctx.cacheDir, "lrc"), "$id.json")

    @Before
    fun setUp() {
        // 触发 manifest 里声明的 App.onCreate，把 App.ctx（cacheDir 的来源）填好
        ApplicationProvider.getApplicationContext<App>()
        ids.forEach { file(it).delete() }
        LyricStore.clearAll()
    }

    @After
    fun tearDown() {
        ids.forEach { file(it).delete() }
        LyricStore.clearAll()
    }

    @Test
    fun round_trip_keeps_raw_lrc_and_yrc() {
        val lrc = "[00:01.00]第一句\n[00:05.00]第二句"
        val yrc = "[1000,500](1000,300,0)第一句"
        LyricStore.writeDisk(990001L, lrc, yrc)

        val got = LyricStore.readDisk(990001L)
        assertEquals(lrc, got?.first)
        assertEquals(yrc, got?.second)
        assertTrue("文件应落在 cacheDir/lrc 下", file(990001L).length() > 0)
    }

    @Test
    fun broken_file_is_dropped_instead_of_crashing() {
        val f = file(990002L)
        f.parentFile?.mkdirs()
        f.writeText("{ 这不是 json")

        assertNull(LyricStore.readDisk(990002L))
        assertTrue("坏文件应被删掉，下次联网重来", !f.exists())
    }

    @Test
    fun blank_payload_counts_as_missing() {
        LyricStore.writeDisk(990003L, "", "  ")
        assertNull(LyricStore.readDisk(990003L))
    }
}
