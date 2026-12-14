package com.skeuo.music.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.BitmapShader
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import com.skeuo.music.App
import com.skeuo.music.R
import com.skeuo.music.util.Prefs
import com.skeuo.music.util.dp
import java.util.Random
import kotlin.math.pow

/**
 * 预览开关：Robolectric 的软件渲染器不支持 Shader，
 * 预览测试置为 true 时用纯色替代渐变/平铺，真机不受影响。
 */
object UiFlags {
    @JvmField var flat: Boolean = false
}

fun Paint.flatOr(flatColor: Int, make: () -> Shader) {
    if (UiFlags.flat) {
        shader = null
        color = flatColor
    } else {
        shader = make()
    }
}

/** 强调色预设：一个播放红 + 五个网红色号 */
object Accent {
    data class Preset(val name: String, val color: Int)

    val PRESETS = listOf(
        Preset(App.ctx.getString(R.string.w_accent_playback_red), 0xFFE64040.toInt()),
        Preset(App.ctx.getString(R.string.w_accent_pantone_blue), 0xFF0F4C81.toInt()),
        Preset(App.ctx.getString(R.string.w_accent_klein_blue), 0xFF002FA7.toInt()),
        Preset(App.ctx.getString(R.string.w_accent_tiffany_blue), 0xFF0ABAB5.toInt()),
        Preset(App.ctx.getString(R.string.w_accent_periwinkle), 0xFF6667AB.toInt()),
        Preset(App.ctx.getString(R.string.w_accent_coral), 0xFFFF6F61.toInt()),
    )
}

/* ---------------- 对比度（WCAG 2.1） ---------------- */

/**
 * WCAG 2.1 相对对比度，1.0（同色）～ 21.0（纯黑白）。
 *
 * 前景带透明度时先按 alpha 合成到背景上再算，和屏幕上真实看到的颜色一致；
 * [bg] 约定为不透明底色（SURFACE/PAPER 都是）。
 *
 * 只在主题/强调色变化后计算一次（见 [Skin.ACTION]/[Skin.DANGER_TEXT] 的缓存），
 * 不在 onDraw 热路径里调用。
 */
internal fun contrastRatio(fg: Int, bg: Int): Double = wcagContrast(fg, bg)

private fun wcagContrast(fg: Int, bg: Int): Double {
    val f = flattenOver(fg, bg)
    val lf = relativeLuminance(f)
    val lb = relativeLuminance(bg)
    val hi = if (lf >= lb) lf else lb
    val lo = if (lf >= lb) lb else lf
    return (hi + 0.05) / (lo + 0.05)
}

private fun flattenOver(fg: Int, bg: Int): Int {
    val a = (fg ushr 24) and 0xFF
    if (a == 0xFF) return fg
    if (a == 0) return bg
    fun blend(f: Int, b: Int) = (f * a + b * (255 - a) + 127) / 255
    return 0xFF000000.toInt() or
        (blend((fg shr 16) and 0xFF, (bg shr 16) and 0xFF) shl 16) or
        (blend((fg shr 8) and 0xFF, (bg shr 8) and 0xFF) shl 8) or
        blend(fg and 0xFF, bg and 0xFF)
}

private fun relativeLuminance(c: Int): Double {
    fun lin(v: Int): Double {
        val s = v / 255.0
        return if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
    }
    return 0.2126 * lin((c shr 16) and 0xFF) +
        0.7152 * lin((c shr 8) and 0xFF) +
        0.0722 * lin(c and 0xFF)
}

/**
 * 皮肤：三套风格 × 一组强调色。
 *
 *  · THEME_PAPER：白纸、黑胶、一条发丝线，强调色只用于"正在发生的事"；
 *  · THEME_AQUA（默认，原 3.4）：银灰拉丝金属、白瓷卡片、Aqua 蓝；
 *
 * 所有颜色都走 getter，切换主题后下一次 invalidate 即生效。
 */
object Skin {

    const val THEME_PAPER = 0
    const val THEME_AQUA = 1
    const val THEME_DARK = 2

    /**
     * LCD 塑料边框的圆角。歌词纸面要和它同一个圆角（"歌词圆角和 LCD 保持一致"），
     * 所以做成常量两边共用——写死两处迟早会走偏。
     */
    const val LCD_RADIUS_DP = 11f

    /** WCAG 正文可读阈值 */
    private const val WCAG_TEXT = 4.5

    /** 播放红基准：危险文字固定用它，不跟随用户选的强调色 */
    private val PLAYBACK_RED = Accent.PRESETS[0].color

    /**
     * 主题/强调色缓存。
     *
     * onDraw 里读皮肤色的次数非常多（每个控件每帧十几次），
     * 原来每次都 `Prefs.theme` → `getSharedPreferences` → 加锁读 map。
     * 这里缓存一份，只有设置页改主题时才更新。
     */
    @Volatile private var modeCache = -1
    @Volatile private var accentCache = Int.MIN_VALUE

    /**
     * 派生色缓存：ACTION / DANGER_TEXT 要在卡片面（SURFACE / 深色 RAISED）上达到 4.5:1，
     * 计算含 pow 与二分，绝不能每帧做。0 是哨兵（产物一律是 FF 不透明色，不可能是 0），
     * 主题/强调色/系统夜间任一变化时清空。
     */
    @Volatile private var actionCache = 0
    @Volatile private var dangerTextCache = 0
    @Volatile private var okTextCache = 0
    @Volatile private var warnTextCache = 0

    private fun resetTints() {
        actionCache = 0
        dangerTextCache = 0
        okTextCache = 0
        warnTextCache = 0
    }

    /**
     * 文字实际落点的基准面：深色卡片现在填 [RAISED]（比 SURFACE 更亮），
     * 按更亮的那个校正，落到 SURFACE 上只会更宽裕；浅色主题仍按 SURFACE。
     */
    // ACTION/DANGER 既可能落在卡片（SURFACE）上，也可能直接落在页面（PAPER）上。
    // 浅色主题取两者中更暗的那个校准：另一个更亮，对比只会更高；
    // 深色主题取更亮的 RAISED 校准，SURFACE 上的对比也只会更高。
    private val textBackdrop: Int
        get() = if (dark) RAISED else if (aqua) PAPER else SURFACE

    /**
     * 当前主题。跟随系统开启时，把系统夜间模式映射成 DARK；
     * 否则用用户手选的档（0/1/2）。缓存只在切换时刷新。
     */
    val mode: Int
        get() {
            var m = modeCache
            if (m < 0) {
                m = if (systemNightCache && Prefs.themeFollowSystem) THEME_DARK else Prefs.theme
                modeCache = m
            }
            return m
        }

    val aqua: Boolean get() = mode == THEME_AQUA
    val dark: Boolean get() = mode == THEME_DARK
    val paper: Boolean get() = mode == THEME_PAPER

    /** 由 App 在系统 UiMode 变化时更新；单独缓存，避免每次 onDraw 读 Configuration */
    @Volatile private var systemNightCache = false
    fun onSystemNightChanged(night: Boolean) {
        if (systemNightCache != night) {
            systemNightCache = night
            if (Prefs.themeFollowSystem) {
                modeCache = -1
                resetCache()
            }
        }
        resetTints()
    }

    fun setTheme(v: Int) {
        val m = v.coerceIn(0, 2)
        Prefs.theme = m
        modeCache = m
        resetCache()
    }

    fun setAccent(index: Int) {
        Prefs.accent = index
        accentCache = index
        resetTints()
    }

    /** 强调色：跟随预设，未选则用主题默认（纸 → 播放红 / 灰蓝 → Aqua 蓝） */
    val accent: Int
        get() {
            var i = accentCache
            if (i == Int.MIN_VALUE) {
                i = Prefs.accent
                accentCache = i
            }
            if (i in Accent.PRESETS.indices) return Accent.PRESETS[i].color
            return if (aqua) 0xFF3B7DE0.toInt() else 0xFFE64040.toInt()
        }

    /* ---------------- 令牌 ---------------- */

    /* 深色底：炭黑 #12151A / 卡片 #1C2027 / 线 #2E333C / 主文 #E8EAED */
    /** 页面底色 */
    val PAPER: Int
        get() = when {
            dark -> 0xFF12151A.toInt()
            aqua -> 0xFFC9CACD.toInt()
            // 纸白：暖象牙纸底，不再是刺眼的纯白 #FFFFFF
            else -> 0xFFF1EBDD.toInt()
        }
    /** 卡片/凹槽面 */
    val SURFACE: Int
        get() = when {
            dark -> 0xFF1C2027.toInt()
            aqua -> 0xFFF3F4F6.toInt()
            else -> 0xFFF8F3E8.toInt()
        }
    val HAIRLINE: Int
        get() = when {
            dark -> 0xFF2E333C.toInt()
            aqua -> 0xFFBFC2C8.toInt()
            else -> 0xFFDDD2BE.toInt()
        }
    val STROKE: Int
        get() = when {
            dark -> 0xFF3A404A.toInt()
            aqua -> 0xFF9DA1A8.toInt()
            else -> 0xFFD2C5AF.toInt()
        }

    /* 深色材质三件套：只用于 dark 分支，浅色主题返回等价的近白/透明，避免调用方分叉 */

    /** 抬起面：比 SURFACE 略亮一档，卡片/铭牌顶面用，代替原来的一整块纯色 */
    val RAISED: Int
        get() = when {
            dark -> 0xFF242A33.toInt()
            aqua -> 0xFFFBFCFD.toInt()
            else -> 0xFFFCF9F2.toInt()
        }

    /** 下沉面：比 SURFACE 略暗，凹槽/输入槽/轨道底用 */
    val SUNKEN: Int
        get() = when {
            dark -> 0xFF101318.toInt()
            aqua -> 0xFFE1E4E8.toInt()
            else -> 0xFFE9E1D1.toInt()
        }

    /** 冷白低透明度：深色下的顶边高光/内沿描边；浅色主题没有冷光语义，给透明 */
    val DARK_RIM: Int
        get() = if (dark) 0x26D6E4FF else 0

    val TEXT_PRIMARY: Int
        get() = when {
            dark -> 0xFFE8EAED.toInt()
            aqua -> 0xFF2E3238.toInt()
            else -> 0xCC000000.toInt()
        }
    val TEXT_SECONDARY: Int
        get() = when {
            dark -> 0xFF9AA0AA.toInt()
            aqua -> 0xFF82878F.toInt()
            else -> 0x66000000.toInt()
        }
    val TEXT_TERTIARY: Int
        get() = when {
            dark -> 0xFF6B7280.toInt()
            aqua -> 0xFF9AA0A8.toInt()
            else -> 0x40000000.toInt()
        }

    /** 播放红 / 选中色：统一用强调色（填充色；文字用 [DANGER_TEXT]） */
    val RED: Int get() = accent
    val RED_DEEP: Int get() = when {
        dark -> shade(accent, 0.78f)
        aqua -> shade(accent, 0.12f)
        else -> 0xFFC14352.toInt()
    }

    /**
     * 可点文字用的强调色：在 SURFACE 上至少 4.5:1（深色按更亮的卡片面 [RAISED] 校正）。
     * 深色底先向白提亮，浅色底先向黑压暗；结果按主题缓存，onDraw 里只读一个 Int。
     */
    val ACTION: Int
        get() {
            var c = actionCache
            if (c == 0) {
                c = readableOn(accent, textBackdrop, lightenFirst = dark)
                actionCache = c
            }
            return c
        }

    /**
     * 危险/播放红作为文字色：固定以播放红为基准，不跟随强调色，
     * 免得用户选了克莱因蓝后“删除”也变成蓝色；填充仍用 [RED]。
     */
    val DANGER_TEXT: Int
        get() {
            var c = dangerTextCache
            if (c == 0) {
                c = readableOn(PLAYBACK_RED, textBackdrop, lightenFirst = dark)
                dangerTextCache = c
            }
            return c
        }

    /** 状态灯：成功 / 注意。这组值按深色底调过（图形 ≥3:1）；做正文请用 [ACTION]/[DANGER_TEXT] */
    val OK: Int = 0xFF2FA24E.toInt()
    val WARN: Int = 0xFFD18B20.toInt()

    /** OK/WARN 作为文字时的可读版本（图形态只需 3:1，正文需要 4.5:1） */
    val OK_TEXT: Int
        get() {
            var c = okTextCache
            if (c == 0) {
                c = readableOn(OK, textBackdrop, lightenFirst = dark)
                okTextCache = c
            }
            return c
        }

    val WARN_TEXT: Int
        get() {
            var c = warnTextCache
            if (c == 0) {
                c = readableOn(WARN, textBackdrop, lightenFirst = dark)
                warnTextCache = c
            }
            return c
        }

    /** 动作蓝（可点的字）：旧命名保留，现在统一走可读的 [ACTION] */
    val BLUE: Int get() = ACTION

    /** 文件级 [contrastRatio] 的 Skin 入口，便于调用方统一从皮肤取 */
    internal fun contrastRatio(fg: Int, bg: Int): Double = wcagContrast(fg, bg)

    val MONO_GREY: Int get() = if (dark) 0xFF8A9099.toInt() else if (aqua) 0xFF7C828B.toInt() else 0xFF737272.toInt()

    /**
     * 把 [base] 调到在 [bg] 上至少 [WCAG_TEXT]:1。
     * 只沿黑/白方向混色（不转色相），二分 10 次收敛；
     * 只在缓存未命中时跑一次，不在 onDraw 热路径里。
     */
    private fun readableOn(base: Int, bg: Int, lightenFirst: Boolean): Int {
        val opaque = base or 0xFF000000.toInt()
        if (wcagContrast(opaque, bg) >= WCAG_TEXT) return opaque
        val extreme = if (lightenFirst) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        // 极端点也不达标（中灰底）时返回极端色，避免无解时死循环
        if (wcagContrast(extreme, bg) < WCAG_TEXT) return extreme
        var lo = 0f
        var hi = 1f
        repeat(10) {
            val mid = (lo + hi) * 0.5f
            if (wcagContrast(blendTo(opaque, extreme, mid), bg) >= WCAG_TEXT) hi = mid else lo = mid
        }
        return blendTo(opaque, extreme, hi)
    }

    /** 线性混色，t=0 取 [from]，t=1 取 [to]；结果强制不透明 */
    private fun blendTo(from: Int, to: Int, t: Float): Int {
        fun mix(a: Int, b: Int) = (a + (b - a) * t).toInt().coerceIn(0, 255)
        return 0xFF000000.toInt() or
            (mix((from shr 16) and 0xFF, (to shr 16) and 0xFF) shl 16) or
            (mix((from shr 8) and 0xFF, (to shr 8) and 0xFF) shl 8) or
            mix(from and 0xFF, to and 0xFF)
    }

    /* 旧命名保留，语义映射到新令牌 */
    val INK get() = TEXT_PRIMARY
    val INK_SOFT get() = TEXT_SECONDARY
    val AQUA get() = accent
    val AQUA_DARK get() = RED_DEEP
    val CARD_LINE get() = STROKE
    /** LCD 字：灰蓝拟物用浅绿、纸白用强调色、深色按约定用琥珀 */
    val LCD_TEXT get() = when {
        dark -> 0xFFFFB347.toInt()
        aqua -> 0xFFA9DB54.toInt()
        else -> accent
    }

    private val cache = HashMap<String, Drawable>()
    private val shaderCache = HashMap<String, Shader>()

    /** 纸面卡片/铭牌的纤维底纹 Shader（按主题缓存，只创建一次） */
    private fun paperSheetShader(ctx: Context): Shader? {
        if (UiFlags.flat) return null
        shaderCache["paper_sheet"]?.let { return it }
        val bmp = paperTile(256, 248f, 243f, 232f, 157)
        val sh = BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
        shaderCache["paper_sheet"] = sh
        return sh
    }

    /** 纸面填充：真机走纤维平铺，flat 预览退化为暖白纯色 */
    private fun paperFill(c: Canvas, p: Paint, ctx: Context, rect: RectF, rad: Float, flatColor: Int) {
        p.style = Paint.Style.FILL
        val sh = paperSheetShader(ctx)
        if (sh != null) {
            p.shader = sh
            p.color = 0xFFFFFFFF.toInt()
        } else {
            p.shader = null
            p.color = flatColor
        }
        c.drawRoundRect(rect, rad, rad, p)
        p.shader = null
        p.style = Paint.Style.FILL
    }

    /* ---------------- 平铺纹理 ---------------- */

    fun steelPlate(ctx: Context): Drawable =
        if (dark) ColorDrawable(PAPER)
        else if (aqua) tile(ctx, "steel", 96) { steelTile(it) }
        else tile(ctx, "paper", 256) { paperTile(it, 241f, 235f, 221f, 113) }

    fun porcelain(ctx: Context): Drawable =
        if (dark) ColorDrawable(SURFACE)
        else if (aqua) tile(ctx, "porcelain", 64) { porcelainTile(it) }
        else tile(ctx, "paper", 256) { paperTile(it, 248f, 243f, 232f, 157) }

    fun aluminum(ctx: Context): Drawable =
        if (dark) ColorDrawable(PAPER)
        else if (aqua) tile(ctx, "alu", 96) { aluminumTile(it) }
        else tile(ctx, "paper", 256) { paperTile(it, 241f, 235f, 221f, 113) }

    private fun tile(ctx: Context, key: String, size: Int, gen: (Int) -> Bitmap): Drawable =
        cache.getOrPut(key) {
            if (UiFlags.flat) {
                ColorDrawable(
                    when (key) {
                        "paper" -> PAPER
                        "porcelain" -> 0xFFF3F4F6.toInt()
                        "alu" -> 0xFFBFC2C8.toInt()
                        else -> 0xFFC9CACD.toInt()
                    }
                )
            } else {
                BitmapDrawable(ctx.resources, gen(size)).apply {
                    setTileModeXY(Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
                }
            }
        }

    /** 换主题/系统夜间/强调色时清掉按主题缓存的纹理与派生色 */
    fun resetCache() {
        cache.clear()
        shaderCache.clear()
        modeCache = -1
        accentCache = Int.MIN_VALUE
        resetTints()
    }

    /* ---------------- 组合质感 ---------------- */

    /**
     * 深色材质的统一打光：顶边一道冷白高光、底部一点环境阴影。
     *
     * 用一条四段纵向渐变一次画完（宽高都取自当前 bounds），
     * 既避免“一整块纯色浮不起来”，也只多一次 drawRoundRect；
     * flat 预览（Robolectric 无 Shader）下退化为无操作，不会崩。
     */
    private fun darkBevel(c: Canvas, p: Paint, rect: RectF, rad: Float, bottomShade: Boolean) {
        p.style = Paint.Style.FILL
        p.flatOr(0x00000000) {
            LinearGradient(
                0f, rect.top, 0f, rect.bottom,
                intArrayOf(
                    DARK_RIM,
                    DARK_RIM and 0x00FFFFFF,
                    0x00000000,
                    if (bottomShade) 0x33000000 else 0x00000000
                ),
                floatArrayOf(0f, 0.08f, 0.82f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        c.drawRoundRect(rect, rad, rad, p)
        p.shader = null
        p.style = Paint.Style.FILL
    }

    /** 卡片：纸 → 白面 + 1px 描边、无投影；灰蓝 → 白瓷渐变 + 描边 + 投影；深色 → 抬起面 + 冷高光 */
    fun card(ctx: Context, radius: Float = 2f): Drawable = SimpleDrawable { c, p, r ->
        if (dark) {
            val rect = rectOf(r, dp(0.5f).toFloat())
            val rad = dp(radius).toFloat()
            p.style = Paint.Style.FILL
            p.color = RAISED
            c.drawRoundRect(rect, rad, rad, p)
            darkBevel(c, p, rect, rad, bottomShade = true)
            p.style = Paint.Style.STROKE
            p.strokeWidth = dp(1f).toFloat()
            p.color = STROKE
            c.drawRoundRect(rect, rad, rad, p)
            p.style = Paint.Style.FILL
            return@SimpleDrawable
        }
        if (!aqua) {
            val rect = rectOf(r, dp(0.5f).toFloat())
            val rad = dp(radius).toFloat()
            // 略亮于纸底的独立纸张：带纤维底纹 + 暖色纸边，不再是一块纯白描边
            paperFill(c, p, ctx, rect, rad, SURFACE)
            p.style = Paint.Style.STROKE
            p.strokeWidth = dp(1f).toFloat()
            p.color = HAIRLINE
            c.drawRoundRect(rect, rad, rad, p)
            // 顶边一道极淡暖白高光，给纸张一点厚度
            p.color = 0x66FFFFFF
            p.strokeWidth = dp(1f).toFloat()
            c.drawLine(rect.left + rad, rect.top + dp(0.5f), rect.right - rad, rect.top + dp(0.5f), p)
            p.style = Paint.Style.FILL
            return@SimpleDrawable
        }
        val pad = dp(7f).toFloat()
        val rect = rectOf(r, pad)
        val rad = dp(radius).toFloat()
        p.setShadowLayer(dp(3.5f).toFloat(), 0f, dp(1.6f).toFloat(), 0x33000000.toInt())
        p.color = 0xFF7E838B.toInt()
        c.drawRoundRect(rect, rad, rad, p)
        p.clearShadowLayer()
        p.flatOr(0xFFFBFCFD.toInt()) {
            LinearGradient(
                0f, rect.top, 0f, rect.bottom,
                intArrayOf(0xFFFFFFFF.toInt(), 0xFFF6F7F9.toInt(), 0xFFE9EBEE.toInt()),
                floatArrayOf(0f, 0.35f, 1f), Shader.TileMode.CLAMP
            )
        }
        c.drawRoundRect(rect, rad, rad, p)
        p.shader = null
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(1f).toFloat()
        p.color = CARD_LINE
        c.drawRoundRect(rect, rad, rad, p)
        p.style = Paint.Style.FILL
    }

    /**
     * 信息铭牌：给「本地曲库头 / 纯本地模式卡」这类内容少、面积大的卡片用。
     * 纸白主题沿用 card（白面描边，本来就不突兀）；
     * 灰蓝主题压成哑光金属铭牌——明度介于拉丝背景与白瓷之间、去掉强投影，
     * 避免一块亮白方块贴在钢灰面板上显得像临时糊上去的。
     */
    fun infoPlate(ctx: Context, radius: Float = 2f): Drawable = SimpleDrawable { c, p, r ->
        if (dark) {
            val rect = rectOf(r, dp(0.5f).toFloat())
            val rad = dp(radius).toFloat()
            p.style = Paint.Style.FILL
            p.color = RAISED
            c.drawRoundRect(rect, rad, rad, p)
            darkBevel(c, p, rect, rad, bottomShade = false)
            p.style = Paint.Style.STROKE
            p.strokeWidth = dp(1f).toFloat()
            p.color = HAIRLINE
            c.drawRoundRect(rect, rad, rad, p)
            p.style = Paint.Style.FILL
            return@SimpleDrawable
        }
        if (!aqua) {
            val rect = rectOf(r, dp(0.5f).toFloat())
            val rad = dp(radius).toFloat()
            paperFill(c, p, ctx, rect, rad, SURFACE)
            p.style = Paint.Style.STROKE
            p.strokeWidth = dp(1f).toFloat()
            p.color = STROKE
            c.drawRoundRect(rect, rad, rad, p)
            p.style = Paint.Style.FILL
            return@SimpleDrawable
        }
        val pad = dp(7f).toFloat()
        val rect = rectOf(r, pad)
        val rad = dp(radius).toFloat()
        p.setShadowLayer(dp(2f).toFloat(), 0f, dp(1f).toFloat(), 0x1C000000.toInt())
        p.color = 0xFF9EA3AA.toInt()
        c.drawRoundRect(rect, rad, rad, p)
        p.clearShadowLayer()
        p.flatOr(0xFFD6D9DD.toInt()) {
            LinearGradient(
                0f, rect.top, 0f, rect.bottom,
                intArrayOf(0xFFE3E5E8.toInt(), 0xFFD4D7DB.toInt(), 0xFFC5C9CE.toInt()),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
            )
        }
        c.drawRoundRect(rect, rad, rad, p)
        p.shader = null
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(1f).toFloat()
        p.color = 0xFFB2B6BC.toInt()
        c.drawRoundRect(rect, rad, rad, p)
        p.style = Paint.Style.FILL
    }

    /** 输入槽：纸 → 浅灰面；灰蓝 → 内凹渐变 */
    fun groove(ctx: Context, radius: Float = 14f): Drawable = SimpleDrawable { c, p, r ->
        if (dark) {
            val rect = rectOf(r, dp(0.5f).toFloat())
            val rad = dp(radius).toFloat()
            p.style = Paint.Style.FILL
            p.color = SUNKEN
            c.drawRoundRect(rect, rad, rad, p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = dp(1f).toFloat()
            p.color = STROKE
            c.drawRoundRect(rect, rad, rad, p)
            p.style = Paint.Style.FILL
            return@SimpleDrawable
        }
        if (!aqua) {
            val rect = rectOf(r, dp(0.5f).toFloat())
            val rad = dp(radius).toFloat()
            p.style = Paint.Style.FILL
            p.color = SUNKEN
            c.drawRoundRect(rect, rad, rad, p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = dp(1f).toFloat()
            p.color = HAIRLINE
            c.drawRoundRect(rect, rad, rad, p)
            p.style = Paint.Style.FILL
            return@SimpleDrawable
        }
        val rect = rectOf(r, dp(3f).toFloat())
        val rad = dp(radius).toFloat()
        p.flatOr(0xFFD9DBDF.toInt()) {
            LinearGradient(
                0f, rect.top, 0f, rect.bottom,
                intArrayOf(0xFFB7BAC1.toInt(), 0xFFD8DADF.toInt(), 0xFFEFF0F2.toInt()),
                floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP
            )
        }
        c.drawRoundRect(rect, rad, rad, p)
        p.shader = null
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(1f).toFloat()
        p.color = 0x66565A62.toInt()
        c.drawRoundRect(rect, rad, rad, p)
        p.style = Paint.Style.FILL
    }

    /**
     * 唱机底板：两种主题都不再铺矩形底板，唱片直接坐在页面背景上。
     * 原先灰蓝主题那块拉丝铝矩形在钢灰背景上边界生硬，看起来像一块
     * 盖在页面上的遮罩；去掉后只保留唱盘自身的投影，观感干净许多。
     */
    fun turntableDeck(ctx: Context, radius: Float = 18f): Drawable =
        SimpleDrawable { _, _, _ -> }

    /** 底部页签底座：纸 → 白底 + 1px 顶线；灰蓝 → 拉丝金属条 */
    fun shelf(ctx: Context): Drawable {
        if (dark) {
            return SimpleDrawable { c, p, r ->
                p.color = SURFACE
                c.drawRect(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat(), p)
                p.color = STROKE
                c.drawRect(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.top + dp(1f).toFloat(), p)
            }
        }
        if (!aqua) {
            return SimpleDrawable { c, p, r ->
                // 透明底：直接露出页面纸纹，只补一条暖色发丝线
                p.color = HAIRLINE
                c.drawRect(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.top + dp(1f).toFloat(), p)
            }
        }
        val base = aluminum(ctx)
        return LayerDrawable(
            arrayOf(
                base,
                SimpleDrawable { c, p, r ->
                    val h = dp(7f).toFloat()
                    p.shader = LinearGradient(
                        0f, r.top.toFloat(), 0f, r.top + h,
                        0x30FFFFFF.toInt(), 0x00000000, Shader.TileMode.CLAMP
                    )
                    c.drawRect(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.top + h, p)
                    p.shader = null
                    p.color = 0x6662666E.toInt()
                    c.drawRect(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.top + dp(1f).toFloat(), p)
                    p.color = 0x55FFFFFF.toInt()
                    c.drawRect(r.left.toFloat(), r.top + dp(1f).toFloat(), r.right.toFloat(), r.top + dp(2f).toFloat(), p)
                }
            )
        )
    }

    private fun rectOf(r: Rect, pad: Float) =
        RectF(r.left + pad, r.top + pad, r.right - pad, r.bottom - pad)

    /* ---------------- 噪声与纹理生成 ---------------- */

    /**
     * 纸面平铺纹理：暖象牙底 + 低频云斑 + 细颗粒 + 少量短纤维/纸屑。
     * 尺寸小（128px）且按主题缓存，平铺后没有明显接缝，功耗可以忽略。
     */
    private fun paperTile(n: Int, r: Float, g: Float, b: Float, seed: Int): Bitmap {
        val coarse = noise(n, n, 16, seed)
        val fine = noise(n, n, 2, seed + 17)
        val px = IntArray(n * n)
        for (i in px.indices) {
            val v = (coarse[i] - 0.5f) * 3.8f + (fine[i] - 0.5f) * 5.4f
            px[i] = argb(r + v, g + v * 0.96f, b + v * 0.88f)
        }
        val rnd = Random(seed.toLong() * 131L + 7L)
        // 短纤维：方向和明暗随机，轻微改变局部色值，像棉浆纸里的纤维
        for (k in 0 until 300) {
            val x0 = rnd.nextFloat() * n
            val y0 = rnd.nextFloat() * n
            val len = 3f + rnd.nextFloat() * 11f
            val ang = rnd.nextFloat() * 6.2831855f
            val dx = Math.cos(ang.toDouble()).toFloat() * len
            val dy = Math.sin(ang.toDouble()).toFloat() * len
            val light = rnd.nextInt(100) < 42
            val a = 6 + rnd.nextInt(10)
            val fr = if (light) 255 else 142
            val fg = if (light) 250 else 122
            val fb = if (light) 240 else 94
            val steps = (len * 2f).toInt().coerceAtLeast(3)
            for (sIdx in 0..steps) {
                val t = sIdx.toFloat() / steps
                val xi = (((x0 + dx * t) % n) + n).toInt() % n
                val yi = (((y0 + dy * t) % n) + n).toInt() % n
                val idx = yi * n + xi
                px[idx] = paperBlend(px[idx], fr, fg, fb, a)
            }
        }
        // 零星纸浆杂点
        for (k in 0 until 80) {
            val idx = rnd.nextInt(n) * n + rnd.nextInt(n)
            px[idx] = if (rnd.nextBoolean()) paperBlend(px[idx], 128, 110, 82, 16)
            else paperBlend(px[idx], 255, 253, 246, 18)
        }
        return bitmap(px, n)
    }

    private fun paperBlend(base: Int, r: Int, g: Int, b: Int, a: Int): Int {
        val ia = 255 - a
        val rr = (((base shr 16) and 0xFF) * ia + r * a) / 255
        val gg = (((base shr 8) and 0xFF) * ia + g * a) / 255
        val bb = ((base and 0xFF) * ia + b * a) / 255
        return 0xFF000000.toInt() or (rr shl 16) or (gg shl 8) or bb
    }

    private fun steelTile(n: Int): Bitmap {
        val fine = noise(n, n, 3, 23)
        val px = IntArray(n * n)
        for (y in 0 until n) for (x in 0 until n) {
            val i = y * n + x
            val streak = ((y * 7 + (x / 11)) % 5 - 2) * 1.6f
            val v = (fine[i] - 0.5f) * 10f + streak
            px[i] = argb(201f + v, 202f + v, 206f + v)
        }
        return bitmap(px, n)
    }

    private fun porcelainTile(n: Int): Bitmap {
        val fine = noise(n, n, 2, 41)
        val px = IntArray(n * n)
        for (i in px.indices) {
            val v = (fine[i] - 0.5f) * 7f
            px[i] = argb(244f + v, 245f + v, 247f + v)
        }
        return bitmap(px, n)
    }

    private fun aluminumTile(n: Int): Bitmap {
        val fine = noise(n, n, 3, 77)
        val px = IntArray(n * n)
        for (y in 0 until n) for (x in 0 until n) {
            val i = y * n + x
            val streak = ((y * 13 + (x / 9)) % 7 - 3) * 2.2f
            val v = (fine[i] - 0.5f) * 9f + streak
            px[i] = argb(191f + v, 194f + v, 200f + v)
        }
        return bitmap(px, n)
    }

    private fun noise(w: Int, h: Int, cell: Int, seed: Int): FloatArray {
        val gw = Math.ceil(w.toDouble() / cell).toInt()
        val gh = if (h <= 1) 1 else Math.ceil(h.toDouble() / cell).toInt()
        val rnd = Random(seed.toLong())
        val grid = FloatArray(gw * gh) { rnd.nextFloat() }
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val fx = x.toFloat() / cell
                val fy = y.toFloat() / cell
                val xi = fx.toInt()
                val yi = fy.toInt()
                val tx = fx - xi
                val ty = fy - yi
                val sx = tx * tx * (3 - 2 * tx)
                val sy = ty * ty * (3 - 2 * ty)
                val x0 = xi % gw
                val x1 = (xi + 1) % gw
                val y0 = (yi % gh) * gw
                val y1 = ((yi + 1) % gh) * gw
                val a = grid[y0 + x0]
                val b = grid[y0 + x1]
                val c = grid[y1 + x0]
                val d = grid[y1 + x1]
                val t = a + (b - a) * sx
                val u = c + (d - c) * sx
                out[y * w + x] = t + (u - t) * sy
            }
        }
        return out
    }

    private fun argb(r: Float, g: Float, b: Float): Int {
        val rr = if (r < 0f) 0 else if (r > 255f) 255 else r.toInt()
        val gg = if (g < 0f) 0 else if (g > 255f) 255 else g.toInt()
        val bb = if (b < 0f) 0 else if (b > 255f) 255 else b.toInt()
        return 0xFF000000.toInt() or (rr shl 16) or (gg shl 8) or bb
    }

    private fun bitmap(px: IntArray, n: Int) =
        Bitmap.createBitmap(px, n, n, Bitmap.Config.ARGB_8888)
}

/** 用 lambda 描述绘制过程的轻量 Drawable，避免为每种质感写一个类 */
class SimpleDrawable(private val render: (Canvas, Paint, Rect) -> Unit) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun draw(canvas: Canvas) {
        paint.reset()
        paint.isAntiAlias = true
        paint.style = Paint.Style.FILL
        render(canvas, paint, bounds)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(cf: android.graphics.ColorFilter?) {}

    @Suppress("OVERRIDE_DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
