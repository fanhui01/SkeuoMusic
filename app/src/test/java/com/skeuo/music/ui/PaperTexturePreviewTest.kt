package com.skeuo.music.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import com.skeuo.music.api.Song
import com.skeuo.music.player.Player
import com.skeuo.music.util.Prefs
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 纸面纹理截图预览（仅测试期生成 /tmp/skeuo-preview/paper/，供人工核查材质） */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h800dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PaperTexturePreviewTest {
    private var oldTheme = 1
    private var oldAccent = -1
    private var oldFollow = false
    private var oldFlat = false

    @Before
    fun setUp() {
        oldTheme = Prefs.theme; oldAccent = Prefs.accent; oldFollow = Prefs.themeFollowSystem; oldFlat = UiFlags.flat
        Prefs.themeFollowSystem = false
        Skin.onSystemNightChanged(false)
        Skin.setTheme(Skin.THEME_PAPER)
        Skin.setAccent(-1)
        UiFlags.flat = false
        Skin.resetCache()
    }

    @After
    fun tearDown() {
        Prefs.theme = oldTheme; Prefs.accent = oldAccent; Prefs.themeFollowSystem = oldFollow
        UiFlags.flat = oldFlat
        Skin.onSystemNightChanged(false)
        Skin.resetCache()
    }

    private fun shot(act: MainActivity, index: Int, name: String) {
        act.show(index)
        val page: View = act.page(index)
        val w = 1080; val h = 2400
        page.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        page.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Skin.PAPER)
        // 画宿主背景再画页面，模拟真实层叠
        val host = page.parent as? View
        host?.draw(canvas)
        page.draw(canvas)
        val dir = File("/tmp/skeuo-preview/paper").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 92, it) }
    }

    @Test
    fun renderPaperTexture() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        Player.setQueue(listOf(Song(186855L, "晴天", "周杰伦", "叶惠美", "", 269000)))
        shot(act, 0, "4_纸纹_唱机")
        shot(act, 5, "5_纸纹_设置")
    }
}
