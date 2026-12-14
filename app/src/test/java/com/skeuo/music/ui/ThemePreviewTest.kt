package com.skeuo.music.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import com.skeuo.music.api.Song
import com.skeuo.music.player.Player
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 灰蓝主题 + 潘通经典蓝：渲染唱机页与设置页，人工检查两套皮肤是否都成立。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h640dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ThemePreviewTest {

    private fun sample() = listOf(
        Song(186855L, "晴天", "周杰伦", "叶惠美", "", 269000),
        Song(186016L, "七里香", "周杰伦", "七里香", "", 299000),
    )

    @Before
    fun aquaMode() {
        UiFlags.flat = true
        Skin.setTheme(Skin.THEME_AQUA)
        Skin.setAccent(1) // 潘通经典蓝
    }

    private fun shot(act: MainActivity, index: Int, name: String) =
        shotTo(act, index, File("/tmp/skeuo-preview/aqua").apply { mkdirs() }, name)

    private fun shotTo(act: MainActivity, index: Int, dir: File, name: String) {
        act.show(index)
        val page = act.page(index)
        val w = 1080
        val h = 1620
        page.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY)
        )
        page.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val scratch = Canvas(Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888))
        repeat(5) {
            scratch.drawColor(Skin.PAPER)
            page.draw(scratch)
        }
        val canvas = Canvas(bmp)
        canvas.drawColor(Skin.PAPER)
        page.draw(canvas)
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 92, it) }
    }

    @Test
    fun renderPaper() {
        Skin.setTheme(Skin.THEME_PAPER)
        Skin.setAccent(-1)
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        Player.setQueue(sample())
        val dir = File("/tmp/skeuo-preview/paper").apply { mkdirs() }
        shotTo(act, 0, dir, "1_纸面_唱机")
        shotTo(act, 5, dir, "2_纸面_设置")
    }

    @Test
    fun renderAqua() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        Player.setQueue(sample())
        shot(act, 0, "1_灰蓝_唱机")
        shot(act, 5, "2_设置")
    }
}
