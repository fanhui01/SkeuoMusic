package com.skeuo.music.ui

import android.app.Application
import android.graphics.drawable.BitmapDrawable
import androidx.test.core.app.ApplicationProvider
import com.skeuo.music.util.Prefs
import org.junit.After
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 纸白主题材质回归：不再是刺眼纯白；页面底纹有可见但不夸张的纤维/云斑变化。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PaperThemeTest {

    private var oldTheme = Skin.THEME_AQUA
    private var oldAccent = -1
    private var oldFollow = false
    private var oldFlat = false

    @Before
    fun setUp() {
        oldTheme = Prefs.theme
        oldAccent = Prefs.accent
        oldFollow = Prefs.themeFollowSystem
        oldFlat = UiFlags.flat
        Prefs.themeFollowSystem = false
        Skin.onSystemNightChanged(false)
        Skin.resetCache()
    }

    @After
    fun tearDown() {
        UiFlags.flat = oldFlat
        Prefs.theme = oldTheme
        Prefs.accent = oldAccent
        Prefs.themeFollowSystem = oldFollow
        Skin.onSystemNightChanged(false)
        Skin.resetCache()
    }

    @Test
    fun paper_is_warm_ivory_not_pure_white() {
        Skin.setTheme(Skin.THEME_PAPER)
        assertNotEquals(0xFFFFFFFF.toInt(), Skin.PAPER)
        val r = (Skin.PAPER shr 16) and 0xFF
        val g = (Skin.PAPER shr 8) and 0xFF
        val b = Skin.PAPER and 0xFF
        assertTrue("纸底应偏暖：R >= G > B", r >= g && g > b)
        // 卡片纸面应比页面纸底略亮，形成纸张层次
        assertTrue("卡片纸面应比纸底亮", (Skin.SURFACE shr 16 and 0xFF) >= r)
        assertTrue("凹槽应比纸底暗", (Skin.SUNKEN and 0xFF) < b + 20)
        assertTrue("纸边应比纸底深", (Skin.HAIRLINE and 0xFF) < b)
    }

    @Test
    fun paper_tile_has_visible_fiber_texture() {
        Skin.setTheme(Skin.THEME_PAPER)
        UiFlags.flat = false
        Skin.resetCache()
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val d = Skin.steelPlate(ctx)
        assertTrue("纸白主题页面底应为平铺纸纹 BitmapDrawable", d is BitmapDrawable)
        val bmp = (d as BitmapDrawable).bitmap
        val seen = HashSet<Int>()
        var minLum = 255
        var maxLum = 0
        for (y in 0 until bmp.height step 2) {
            for (x in 0 until bmp.width step 2) {
                val c = bmp.getPixel(x, y)
                seen.add(c)
                val lum = (((c shr 16) and 0xFF) * 30 + ((c shr 8) and 0xFF) * 59 + (c and 0xFF) * 11) / 100
                if (lum < minLum) minLum = lum
                if (lum > maxLum) maxLum = lum
            }
        }
        assertTrue("纸纹应有丰富的纤维/颗粒层次，实际仅 ${seen.size} 色", seen.size >= 30)
        val delta = maxLum - minLum
        assertTrue("纸纹对比要克制（不过分花哨），实际亮度差 $delta", delta in 3..32)
    }
}
