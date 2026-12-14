package com.skeuo.music.ui

import com.skeuo.music.util.Prefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 深色主题令牌回归：深色档的页面/卡片/文字必须真的是深色/浅字，
 * 跟随系统开启且系统处于夜间时，mode 必须映射成 DARK。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DarkThemeTest {

    private var oldTheme = 1
    private var oldFollow = false

    @Before
    fun save() {
        oldTheme = Prefs.theme
        oldFollow = Prefs.themeFollowSystem
    }

    @After
    fun restore() {
        Prefs.theme = oldTheme
        Prefs.themeFollowSystem = oldFollow
        Skin.onSystemNightChanged(false)
        Skin.resetCache()
    }

    @Test
    fun dark_tokens_are_dark_background_and_light_text() {
        Prefs.themeFollowSystem = false
        Skin.setTheme(Skin.THEME_DARK)
        assertTrue("深色页面底应是深色", Skin.PAPER and 0xFFFFFF < 0x333333)
        assertTrue("深色卡片应比页面底亮一点", Skin.SURFACE > Skin.PAPER)
        assertTrue("深色主文应是浅色", (Skin.TEXT_PRIMARY ushr 24) == 0xFF)
        assertEquals("深色 LCD 用琥珀", 0xFFFFB347.toInt(), Skin.LCD_TEXT)
    }

    @Test
    fun manual_theme_unaffected_by_system_night() {
        Prefs.themeFollowSystem = false
        Skin.setTheme(Skin.THEME_PAPER)
        Skin.onSystemNightChanged(true)
        assertEquals("手选纸白时系统夜间不应覆盖", Skin.THEME_PAPER, Skin.mode)
        // 纸白主题是暖象牙纸色，不再是刺眼纯白
        assertNotEquals(0xFFFFFFFF.toInt(), Skin.PAPER)
        val r = (Skin.PAPER shr 16) and 0xFF
        val g = (Skin.PAPER shr 8) and 0xFF
        val bl = Skin.PAPER and 0xFF
        assertTrue("纸白应偏暖（R ≥ G > B）", r >= g && g > bl)
    }

    @Test
    fun follow_system_maps_night_to_dark() {
        Prefs.themeFollowSystem = true
        Skin.setTheme(Skin.THEME_AQUA)   // 手选灰蓝，但跟随系统开启
        Skin.onSystemNightChanged(true)
        assertEquals("系统夜间 + 跟随 → 深色", Skin.THEME_DARK, Skin.mode)
        assertNotEquals(0xFFFFFFFF.toInt(), Skin.PAPER)

        Skin.onSystemNightChanged(false)
        assertEquals("系统日间 + 跟随 → 回到手选灰蓝", Skin.THEME_AQUA, Skin.mode)
    }

    @Test
    fun theme_coerced_to_valid_range() {
        Skin.setTheme(99)
        assertEquals(Skin.THEME_DARK, Skin.mode)
        Skin.setTheme(-5)
        assertEquals(Skin.THEME_PAPER, Skin.mode)
    }
}
