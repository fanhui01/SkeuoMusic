package com.skeuo.music.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/**
 * 唱臂姿态对照图：播放（落针）/ 暂停（抬针）/ 内圈（接近曲末）。
 * 输出到 /tmp/skeuo-preview/ui/19_唱臂姿态.png，供人工核对拟物效果。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h800dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TonearmPreviewTest {

    private fun put(v: Any, name: String, value: Any) {
        val f = v.javaClass.getDeclaredField(name)
        f.isAccessible = true
        when (value) {
            is Float -> f.setFloat(v, value)
            is Boolean -> f.setBoolean(v, value)
            is Int -> f.setInt(v, value)
            else -> f.set(v, value)
        }
    }

    private fun shoot(armT: Float, lift: Float): Bitmap {
        val ctx = RuntimeEnvironment.getApplication()
        val v = TurntableView(ctx).apply { maxSizeDp = 240f }
        v.measure(
            View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY)
        )
        v.layout(0, 0, 720, 720)
        put(v, "armT", armT)
        put(v, "armTTarget", armT)
        put(v, "lift", lift)
        put(v, "liftTarget", lift)
        val bmp = Bitmap.createBitmap(720, 720, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(0xFFD8DBDF.toInt())
        v.draw(c)
        return bmp
    }

    @Test
    fun tonearm_states() {
        val states = listOf(0.02f to 0f, 0.45f to 1f, 0.97f to 0f)
        val out = Bitmap.createBitmap(720 * 3, 720, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.WHITE)
        states.forEachIndexed { i, (arm, lift) ->
            c.drawBitmap(shoot(arm, lift), (i * 720).toFloat(), 0f, null)
        }
        val dir = File("/tmp/skeuo-preview/ui").apply { mkdirs() }
        FileOutputStream(File(dir, "19_唱臂姿态.png")).use {
            out.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        out.recycle()
    }
}
