package com.skeuo.music.ui

import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.skeuo.music.App
import com.skeuo.music.api.Song
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 每日推荐的"推荐理由"排版回归。
 *
 * 服务端对没有理由的歌返回 JSON null，org.json 的 optString 会把它变成字符串 "null"，
 * 曾经导致列表里真的显示一行 "null 赵雷 · 无法长大"。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DailyReasonTest {

    @Before
    fun setup() {
        App.ctx
    }

    private fun subTextOf(reason: String): String {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val row = SongRow(ctx)
        row.bind(Song(1L, "鼓楼", "赵雷", "无法长大", "", 252000, reason = reason), 0, false)
        val sub = SongRow::class.java.getDeclaredField("sub").apply { isAccessible = true }
        return (sub.get(row) as TextView).text.toString()
    }

    @Test
    fun nullReasonFallsBackToArtistAndAlbum() {
        for (bad in listOf("null", "", "  ", "NULL")) {
            val text = subTextOf(bad)
            assertFalse("reason=<$bad> 不该出现在副行里", text.contains("null", true))
            assertTrue("副行应保留歌手与专辑，实际是 <$text>", text.contains("赵雷") && text.contains("无法长大"))
        }
    }

    @Test
    fun realReasonIsKept() {
        val text = subTextOf("超 76% 人播放")
        assertTrue("有理由时应原样显示，实际是 <$text>", text.startsWith("超 76% 人播放"))
        assertTrue(text.contains("赵雷 · 无法长大"))
    }
}
