package com.skeuo.music.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.os.Build
import com.skeuo.music.R
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 启动图标预览（仅测试期，输出到 /tmp/skeuo-preview/ui） */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h640dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IconPreviewTest {

    @Test
    fun render() {
        if (Build.VERSION.SDK_INT < 26) return
        val act = Robolectric.buildActivity(Activity::class.java).setup().get()
        val size = 432
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.parseColor("#E7E9EC"))   // adaptive icon 的背景色
        val d: Drawable = act.getDrawable(R.drawable.ic_launcher_foreground)!!
        d.setBounds(0, 0, size, size)
        d.draw(c)
        val dir = File("/tmp/skeuo-preview/ui")
        if (!dir.exists()) dir.mkdirs()
        File(dir, "17_图标.png").outputStream().use {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
        }

        // 状态栏歌词 logo：深底预览（状态栏中通常被着色为前景色）
        val logo: Drawable = act.getDrawable(R.drawable.ic_lyric_logo)!!
        val b2 = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888)
        val c2 = Canvas(b2)
        c2.drawColor(Color.parseColor("#E7E9EC"))
        logo.setBounds(16, 16, 176, 176)
        logo.draw(c2)
        File(dir, "18_歌词logo.png").outputStream().use {
            b2.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
