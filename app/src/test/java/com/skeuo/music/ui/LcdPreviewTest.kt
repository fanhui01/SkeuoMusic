package com.skeuo.music.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import com.skeuo.music.util.dp
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 把 LCD 单独放大绘制出来，检查字号、基线、左右对齐 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h800dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LcdPreviewTest {

    @Before
    fun flat() {
        UiFlags.flat = false
    }

    @Test
    fun renderLcd() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val view = LcdView(ctx).apply {
            title = "晴天"
            artist = "周杰伦"
            position = 83_000L
            total = 269_000L
            track = 3
            playing = true
        }
        val w = 1000
        val h = dp(78f)
        view.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h * 2, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(0xFFC9CACD.toInt())
        c.save()
        c.scale(1f, 2f)
        view.draw(c)
        c.restore()
        File("/tmp/skeuo-preview/ui", "12_LCD.png").outputStream().use {
            bmp.compress(Bitmap.CompressFormat.PNG, 96, it)
        }
    }
}
