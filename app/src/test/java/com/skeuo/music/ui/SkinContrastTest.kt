package com.skeuo.music.ui

import com.skeuo.music.util.Prefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

/**
 * 皮肤可读性回归：三套主题 × 六个强调色下，
 * 动作色与危险文字色在卡片面（SURFACE）上都必须达到 WCAG AA 4.5:1。
 *
 * 只读颜色令牌，不做像素渲染；对比度走 [Skin.contrastRatio]，
 * 与生产代码使用同一套 WCAG 2.1 公式（含 alpha 合成）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SkinContrastTest {

    private var oldTheme = Skin.THEME_AQUA
    private var oldAccent = -1
    private var oldFollow = false

    @Before
    fun saveState() {
        oldTheme = Prefs.theme
        oldAccent = Prefs.accent
        oldFollow = Prefs.themeFollowSystem
        Prefs.themeFollowSystem = false
        Skin.onSystemNightChanged(false)
        Skin.resetCache()
    }

    @After
    fun restoreState() {
        Prefs.theme = oldTheme
        Prefs.accent = oldAccent
        Prefs.themeFollowSystem = oldFollow
        Skin.onSystemNightChanged(false)
        Skin.resetCache()
    }

    @Test
    fun action_and_danger_text_reach_wcag_aa_on_every_theme_and_accent() {
        assertEquals("Accent.PRESETS 应有六个色号", 6, Accent.PRESETS.size)

        val failures = mutableListOf<String>()
        for (theme in intArrayOf(Skin.THEME_PAPER, Skin.THEME_AQUA, Skin.THEME_DARK)) {
            for (accentIndex in Accent.PRESETS.indices) {
                withThemeAndAccent(theme, accentIndex) {
                    val where = "${themeName(theme)} / ${Accent.PRESETS[accentIndex].name}"
                    checkContrast(failures, where, "ACTION", Skin.ACTION)
                    checkContrast(failures, where, "DANGER_TEXT", Skin.DANGER_TEXT)
                    checkContrast(failures, where, "OK_TEXT", Skin.OK_TEXT)
                    checkContrast(failures, where, "WARN_TEXT", Skin.WARN_TEXT)
                }
            }
        }

        if (failures.isNotEmpty()) {
            fail(
                "以下组合的文字色对 SURFACE 未达到 WCAG AA 4.5:1：\n" +
                    failures.joinToString("\n")
            )
        }
    }

    @Test
    fun wcag_reference_points_are_sane() {
        assertEquals(
            "同色对比度应为 1",
            1.0,
            Skin.contrastRatio(0xFF777777.toInt(), 0xFF777777.toInt()),
            1e-9
        )
        assertEquals(
            "纯黑/纯白对比度应为 21",
            21.0,
            Skin.contrastRatio(0xFF000000.toInt(), 0xFFFFFFFF.toInt()),
            1e-9
        )
    }

    /**
     * 每个组合单独切换并恢复旧值，避免 Skin 的主题/强调色缓存把相邻组合串在一起。
     */
    private fun withThemeAndAccent(theme: Int, accentIndex: Int, block: () -> Unit) {
        val previousTheme = Prefs.theme
        val previousAccent = Prefs.accent
        try {
            Prefs.themeFollowSystem = false
            Skin.setTheme(theme)
            Skin.setAccent(accentIndex)
            Skin.resetCache()

            assertEquals("主题未生效：$theme", theme, Skin.mode)
            assertEquals(
                "强调色未生效：${Accent.PRESETS[accentIndex].name}",
                Accent.PRESETS[accentIndex].color,
                Skin.accent
            )
            block()
        } finally {
            Prefs.theme = previousTheme
            Prefs.accent = previousAccent
            Skin.resetCache()
        }
    }

    private fun checkContrast(
        failures: MutableList<String>,
        where: String,
        token: String,
        foreground: Int
    ) {
        val surface = Skin.SURFACE
        val ratio = Skin.contrastRatio(foreground, surface)
        if (ratio < WCAG_AA) {
            failures += String.format(
                Locale.US,
                "%s  %s #%08X / SURFACE #%08X = %.2f:1",
                where, token, foreground, surface, ratio
            )
        }
    }

    private fun themeName(theme: Int): String = when (theme) {
        Skin.THEME_PAPER -> "纸白"
        Skin.THEME_AQUA -> "灰蓝"
        Skin.THEME_DARK -> "深色"
        else -> "主题$theme"
    }

    private companion object {
        const val WCAG_AA = 4.5
    }
}
