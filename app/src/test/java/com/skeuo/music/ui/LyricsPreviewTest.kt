package com.skeuo.music.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import com.skeuo.music.util.Lrc
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 歌词纸面：渲染预览 + 跟随播放位置换行 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h800dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LyricsPreviewTest {

    private val lrc = """
        [00:00.00]晴天 - 周杰伦
        [00:02.00]故事的小黄花
        [00:07.00]从出生那年就飘着 童年的荡秋千 随记忆一直晃到现在
        [00:14.00]吹着前奏望着天空 我想起花瓣试着掉落
        [00:21.00]为你翘课的那一天 花落的那一天 教室的那一间
        [00:28.00]消失的下雨天 我好想再淋一遍
        [00:35.00]没想到失去的勇气我还留着
    """.trimIndent()

    @Before
    fun flat() { UiFlags.flat = false }

    private fun view(width: Int, height: Int, t: Long, drive: Boolean = true): LyricsView {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        return LyricsView(ctx).apply {
            lines = Lrc.parse(lrc)
            if (drive) timeProvider = { t }
            measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, width, height)
        }
    }

    private fun shoot(v: View, name: String, w: Int, h: Int) {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(0xFFFDFDFB.toInt())
        v.draw(c)
        File("/tmp/skeuo-preview/ui", "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 96, it) }
    }

    @Test
    fun renderLyrics() {
        val w = 1000
        val h = 900
        shoot(view(w, h, 15_500L), "13_歌词", w, h)
        val empty = LyricsView(org.robolectric.RuntimeEnvironment.getApplication()).apply {
            measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, w, h)
        }
        shoot(empty, "14_歌词_空态", w, h)
    }

    @Test
    fun followsProgress() {
        val v = view(1000, 900, 0L, drive = false)
        v.progress(1_000L)
        // 第一帧落在第 1 句（0s 那句）
        v.draw(Canvas(Bitmap.createBitmap(1000, 900, Bitmap.Config.ARGB_8888)))
        assertEquals("1s 应停在第 0 句", 0, v.currentLineIndex())

        // 推进到 22s：不改任何其它状态，只推播放位置
        v.progress(22_000L)
        v.draw(Canvas(Bitmap.createBitmap(1000, 900, Bitmap.Config.ARGB_8888)))
        assertEquals("22s 应跳到第 4 句", 4, v.currentLineIndex())

        // 再往回退（拖动唱针）
        v.progress(8_000L)
        v.draw(Canvas(Bitmap.createBitmap(1000, 900, Bitmap.Config.ARGB_8888)))
        assertEquals("8s 应回到第 2 句", 2, v.currentLineIndex())
    }
}
