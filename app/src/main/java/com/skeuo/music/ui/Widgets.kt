package com.skeuo.music.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import com.skeuo.music.App
import com.skeuo.music.R
import com.skeuo.music.api.Song
import com.skeuo.music.util.Download
import com.skeuo.music.util.Lrc
import com.skeuo.music.util.dp
import com.skeuo.music.util.mmss
import com.skeuo.music.util.sp
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.ceil
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 手绘拟物图标：纯 Canvas 路径，不引矢量资源，省体积。
 *
 * 线宽只保留三档，避免 18/21/27dp 混用时每个图标各写一个“看起来差不多”的值：
 *  · 细线 .10s：导航、列表、普通动作
 *  · 粗线 .12s：需要更强视觉重量的状态图标
 *  · 重线 .14s：播放/暂停、强调动作
 */
object Icons {
    const val COMMENT = 5
    const val SEARCH = 6
    const val USER = 7
    const val NOTE = 8
    const val HEART = 9
    const val BACK = 10
    const val REFRESH = 11
    const val POWER = 12
    const val ARROW_RIGHT = 13
    const val CHECK = 14
    const val USB = 15
    const val ALBUM = 16
    const val ORDER = 17
    const val SHUFFLE = 18
    const val REPEAT = 19
    const val SETTINGS = 20
    /** 通知栏媒体键：系统会把它们直接画在通知按钮上 */
    const val PLAY = 21
    const val PAUSE = 22
    const val PREV = 23
    const val NEXT = 24

    /**
     * 图标的中文名。
     * 自绘控件没有文字节点，读屏软件只能拿到 contentDescription，
     * 之前整排圆形键都是"未标记的按钮"。
     */
    fun label(kind: Int): String = App.ctx.getString(
        when (kind) {
            COMMENT -> R.string.w_icon_comment
            SEARCH -> R.string.w_icon_search
            USER -> R.string.w_icon_user
            NOTE -> R.string.w_icon_note
            HEART -> R.string.w_icon_heart
            BACK -> R.string.w_icon_back
            REFRESH -> R.string.w_icon_refresh
            POWER -> R.string.w_icon_power
            ARROW_RIGHT -> R.string.w_icon_arrow_right
            CHECK -> R.string.w_icon_checked
            USB -> R.string.w_icon_usb
            ALBUM -> R.string.w_icon_album
            ORDER -> R.string.w_icon_order
            SHUFFLE -> R.string.w_icon_shuffle
            REPEAT -> R.string.w_icon_repeat
            SETTINGS -> R.string.w_icon_settings
            PLAY -> R.string.w_icon_play
            PAUSE -> R.string.w_icon_pause
            PREV -> R.string.w_icon_prev
            NEXT -> R.string.w_icon_next
            else -> R.string.w_icon_fallback
        }
    )

    fun draw(c: Canvas, p: Paint, kind: Int, cx: Float, cy: Float, s: Float, color: Int) {
        p.reset()
        p.isAntiAlias = true
        p.color = color
        p.style = Paint.Style.FILL
        when (kind) {
            COMMENT -> {
                c.drawRoundRect(RectF(cx - s * 0.5f, cy - s * 0.46f, cx + s * 0.5f, cy + s * 0.28f), s * 0.16f, s * 0.16f, p)
                val t = Path()
                t.moveTo(cx - s * 0.26f, cy + s * 0.2f)
                t.lineTo(cx - s * 0.34f, cy + s * 0.5f)
                t.lineTo(cx - s * 0.02f, cy + s * 0.24f)
                t.close()
                c.drawPath(t, p)
            }
            SEARCH -> {
                p.style = Paint.Style.STROKE
                p.strokeWidth = s * 0.14f
                p.strokeCap = Paint.Cap.ROUND
                c.drawCircle(cx - s * 0.07f, cy - s * 0.07f, s * 0.3f, p)
                c.drawLine(cx + s * 0.14f, cy + s * 0.14f, cx + s * 0.4f, cy + s * 0.4f, p)
            }
            USER -> {
                c.drawCircle(cx, cy - s * 0.24f, s * 0.21f, p)
                val body = Path()
                val rect = RectF(cx - s * 0.42f, cy + s * 0.04f, cx + s * 0.42f, cy + s * 0.86f)
                body.arcTo(rect, 180f, 180f)
                body.close()
                c.drawPath(body, p)
            }
            NOTE -> {
                c.drawOval(RectF(cx - s * 0.34f, cy + s * 0.08f, cx + s * 0.08f, cy + s * 0.5f), p)
                val stemX = cx + s * 0.04f
                p.strokeWidth = s * 0.10f
                p.strokeCap = Paint.Cap.BUTT
                p.style = Paint.Style.STROKE
                c.drawLine(stemX, cy + s * 0.14f, stemX, cy - s * 0.45f, p)
                p.style = Paint.Style.FILL
                val flag = Path()
                flag.moveTo(stemX, cy - s * 0.45f)
                flag.quadTo(stemX + s * 0.34f, cy - s * 0.36f, stemX + s * 0.2f, cy - s * 0.05f)
                flag.lineTo(stemX, cy - s * 0.16f)
                flag.close()
                c.drawPath(flag, p)
            }
            BACK -> {
                p.style = Paint.Style.STROKE
                p.strokeWidth = s * 0.12f
                p.strokeCap = Paint.Cap.ROUND
                p.strokeJoin = Paint.Join.ROUND
                c.drawLine(cx + s * 0.28f, cy, cx - s * 0.24f, cy, p)
                val q = Path()
                q.moveTo(cx - s * 0.02f, cy - s * 0.26f)
                q.lineTo(cx - s * 0.28f, cy)
                q.lineTo(cx - s * 0.02f, cy + s * 0.26f)
                c.drawPath(q, p)
            }
            ARROW_RIGHT -> {
                p.style = Paint.Style.STROKE
                p.strokeWidth = s * 0.12f
                p.strokeCap = Paint.Cap.ROUND
                p.strokeJoin = Paint.Join.ROUND
                c.drawLine(cx - s * 0.28f, cy, cx + s * 0.24f, cy, p)
                val q = Path()
                q.moveTo(cx + s * 0.02f, cy - s * 0.26f)
                q.lineTo(cx + s * 0.28f, cy)
                q.lineTo(cx + s * 0.02f, cy + s * 0.26f)
                c.drawPath(q, p)
            }
            ALBUM -> {
                // 唱片：外圈 + 内圈 + 中心孔
                p.style = Paint.Style.STROKE
                p.strokeWidth = s * 0.10f
                c.drawCircle(cx, cy, s * 0.38f, p)
                c.drawCircle(cx, cy, s * 0.26f, p)
                p.style = Paint.Style.FILL
                c.drawCircle(cx, cy, s * 0.07f, p)
            }
            ORDER -> {
                // 三条竖线 + 底部箭头：顺序播放
                p.style = Paint.Style.STROKE
                p.strokeWidth = s * 0.10f
                p.strokeCap = Paint.Cap.ROUND
                for (i in 0 until 3) {
                    val y = cy - s * 0.26f + i * s * 0.22f
                    c.drawLine(cx - s * 0.34f, y, cx + s * 0.16f, y, p)
                }
                c.drawLine(cx + s * 0.16f, cy - s * 0.04f, cx + s * 0.36f, cy - s * 0.04f, p)
                p.style = Paint.Style.FILL
                val q = Path()
                q.moveTo(cx + s * 0.38f, cy - s * 0.04f)
                q.lineTo(cx + s * 0.16f, cy - s * 0.2f)
                q.lineTo(cx + s * 0.16f, cy + s * 0.12f)
                q.close()
                c.drawPath(q, p)
            }
            SHUFFLE -> {
                p.style = Paint.Style.STROKE
                p.strokeWidth = s * 0.10f
                p.strokeCap = Paint.Cap.ROUND
                p.strokeJoin = Paint.Join.ROUND
                val a = Path()
                a.moveTo(cx - s * 0.36f, cy - s * 0.22f)
                a.lineTo(cx - s * 0.1f, cy + s * 0.22f)
                a.lineTo(cx + s * 0.16f, cy - s * 0.22f)
                c.drawPath(a, p)
                val b = Path()
                b.moveTo(cx - s * 0.36f, cy + s * 0.22f)
                b.lineTo(cx - s * 0.16f, cy + s * 0.04f)
                c.drawPath(b, p)
                c.drawLine(cx + s * 0.16f, cy - s * 0.22f, cx + s * 0.3f, cy - s * 0.22f, p)
                c.drawLine(cx + s * 0.2f, cy + s * 0.22f, cx + s * 0.3f, cy + s * 0.22f, p)
                p.style = Paint.Style.FILL
                val t1 = Path()
                t1.moveTo(cx + s * 0.40f, cy - s * 0.22f)
                t1.lineTo(cx + s * 0.22f, cy - s * 0.34f)
                t1.lineTo(cx + s * 0.22f, cy - s * 0.10f)
                t1.close()
                c.drawPath(t1, p)
                val t2 = Path()
                t2.moveTo(cx + s * 0.40f, cy + s * 0.22f)
                t2.lineTo(cx + s * 0.22f, cy + s * 0.10f)
                t2.lineTo(cx + s * 0.22f, cy + s * 0.34f)
                t2.close()
                c.drawPath(t2, p)
            }
            REPEAT -> {
                p.style = Paint.Style.STROKE
                p.strokeWidth = s * 0.10f
                p.strokeCap = Paint.Cap.ROUND
                val rr = RectF(cx - s * 0.34f, cy - s * 0.28f, cx + s * 0.34f, cy + s * 0.28f)
                c.drawArc(rr, -60f, 300f, false, p)
                p.style = Paint.Style.FILL
                val q = Path()
                q.moveTo(cx + s * 0.06f, cy - s * 0.44f)
                q.lineTo(cx + s * 0.40f, cy - s * 0.26f)
                q.lineTo(cx + s * 0.08f, cy - s * 0.10f)
                q.close()
                c.drawPath(q, p)
                // 中间一枚小唱片（环 + 中心孔）：单曲循环，不用数字，和整体唱机主题一致
                p.style = Paint.Style.STROKE
                p.strokeWidth = s * 0.10f
                c.drawCircle(cx, cy, s * 0.135f, p)
                p.style = Paint.Style.FILL
                c.drawCircle(cx, cy, s * 0.032f, p)
            }
            USB -> {
                p.style = Paint.Style.STROKE
                p.strokeWidth = s * 0.10f
                p.strokeCap = Paint.Cap.ROUND
                c.drawLine(cx, cy - s * 0.38f, cx, cy + s * 0.30f, p)
                c.drawLine(cx, cy + s * 0.06f, cx - s * 0.25f, cy - s * 0.10f, p)
                c.drawLine(cx - s * 0.25f, cy - s * 0.10f, cx - s * 0.25f, cy - s * 0.22f, p)
                c.drawLine(cx, cy + s * 0.18f, cx + s * 0.25f, cy + s * 0.02f, p)
                c.drawLine(cx + s * 0.25f, cy + s * 0.02f, cx + s * 0.25f, cy - s * 0.10f, p)
                p.style = Paint.Style.FILL
                // 顶部箭头
                val q = Path()
                q.moveTo(cx, cy - s * 0.50f)
                q.lineTo(cx - s * 0.13f, cy - s * 0.30f)
                q.lineTo(cx + s * 0.13f, cy - s * 0.30f)
                q.close()
                c.drawPath(q, p)
                // 底部圆 / 左圆 / 右方
                c.drawCircle(cx, cy + s * 0.38f, s * 0.095f, p)
                c.drawCircle(cx - s * 0.25f, cy - s * 0.30f, s * 0.085f, p)
                c.drawRect(cx + s * 0.19f, cy - s * 0.21f, cx + s * 0.31f, cy - s * 0.09f, p)
            }
            CHECK -> {
                p.style = Paint.Style.STROKE
                p.strokeWidth = s * 0.14f
                p.strokeCap = Paint.Cap.ROUND
                p.strokeJoin = Paint.Join.ROUND
                val q = Path()
                q.moveTo(cx - s * 0.30f, cy + s * 0.02f)
                q.lineTo(cx - s * 0.06f, cy + s * 0.26f)
                q.lineTo(cx + s * 0.32f, cy - s * 0.26f)
                c.drawPath(q, p)
            }
            REFRESH -> {
                p.style = Paint.Style.STROKE
                p.strokeWidth = s * 0.12f
                p.strokeCap = Paint.Cap.ROUND
                val rr = RectF(cx - s * 0.32f, cy - s * 0.32f, cx + s * 0.32f, cy + s * 0.32f)
                c.drawArc(rr, -50f, 285f, false, p)
                // 箭头
                p.style = Paint.Style.FILL
                val q = Path()
                q.moveTo(cx + s * 0.10f, cy - s * 0.44f)
                q.lineTo(cx + s * 0.44f, cy - s * 0.24f)
                q.lineTo(cx + s * 0.14f, cy - s * 0.08f)
                q.close()
                c.drawPath(q, p)
            }
            POWER -> {
                p.style = Paint.Style.STROKE
                p.strokeWidth = s * 0.12f
                p.strokeCap = Paint.Cap.ROUND
                val rr = RectF(cx - s * 0.32f, cy - s * 0.30f, cx + s * 0.32f, cy + s * 0.34f)
                c.drawArc(rr, -60f, 300f, false, p)
                c.drawLine(cx, cy - s * 0.44f, cx, cy - s * 0.02f, p)
            }
            HEART -> {
                val rr = s * 0.23f
                c.drawCircle(cx - s * 0.23f, cy - s * 0.16f, rr, p)
                c.drawCircle(cx + s * 0.23f, cy - s * 0.16f, rr, p)
                val t = Path()
                t.moveTo(cx - s * 0.46f, cy - s * 0.06f)
                t.lineTo(cx + s * 0.46f, cy - s * 0.06f)
                t.lineTo(cx, cy + s * 0.52f)
                t.close()
                c.drawPath(t, p)
            }
            SETTINGS -> {
                // 齿轮：8 齿实心轮廓（齿顶弧 / 齿根弧交替，弧与弧之间自然连成齿侧），
                // 中间用 EVEN_ODD 挖一个圆孔。比原先"圆环 + 八根放射线"更像一枚真齿轮。
                val teeth = 8
                val step = 360f / teeth
                val rOut = s * 0.47f
                val rIn = s * 0.335f
                val rHole = s * 0.155f
                val outer = RectF(cx - rOut, cy - rOut, cx + rOut, cy + rOut)
                val inner = RectF(cx - rIn, cy - rIn, cx + rIn, cy + rIn)
                val g = Path()
                g.fillType = Path.FillType.EVEN_ODD
                for (i in 0 until teeth) {
                    val a = i * step
                    // 齿顶占一个齿距的 40%，其余是齿根；齿深够，18dp 下也能认出齿轮
                    g.arcTo(outer, a - step * 0.20f, step * 0.40f, i == 0)
                    g.arcTo(inner, a + step * 0.20f, step * 0.60f, false)
                }
                g.close()
                g.addCircle(cx, cy, rHole, Path.Direction.CW)
                c.drawPath(g, p)
            }
            PLAY -> {
                val q = Path()
                q.moveTo(cx - s * 0.26f, cy - s * 0.38f)
                q.lineTo(cx + s * 0.38f, cy)
                q.lineTo(cx - s * 0.26f, cy + s * 0.38f)
                q.close()
                c.drawPath(q, p)
            }
            PAUSE -> {
                val w = s * 0.17f
                val h = s * 0.74f
                c.drawRoundRect(cx - s * 0.28f, cy - h / 2f, cx - s * 0.28f + w, cy + h / 2f, s * 0.05f, s * 0.05f, p)
                c.drawRoundRect(cx + s * 0.11f, cy - h / 2f, cx + s * 0.11f + w, cy + h / 2f, s * 0.05f, s * 0.05f, p)
            }
            PREV -> {
                val q = Path()
                q.moveTo(cx + s * 0.30f, cy - s * 0.34f)
                q.lineTo(cx - s * 0.26f, cy)
                q.lineTo(cx + s * 0.30f, cy + s * 0.34f)
                q.close()
                c.drawPath(q, p)
                c.drawRoundRect(cx - s * 0.40f, cy - s * 0.34f, cx - s * 0.28f, cy + s * 0.34f, s * 0.04f, s * 0.04f, p)
            }
            NEXT -> {
                val q = Path()
                q.moveTo(cx - s * 0.30f, cy - s * 0.34f)
                q.lineTo(cx + s * 0.26f, cy)
                q.lineTo(cx - s * 0.30f, cy + s * 0.34f)
                q.close()
                c.drawPath(q, p)
                c.drawRoundRect(cx + s * 0.28f, cy - s * 0.34f, cx + s * 0.40f, cy + s * 0.34f, s * 0.04f, s * 0.04f, p)
            }
        }
    }

}

/* ============================ Hi-Res 小金标 ============================ */

/**
 * 官方 Hi-Res AUDIO 认证标：上半黄底黑字 Hi-Res，中间一道弧，下半深棕底金字 AUDIO。
 *
 * v6.2 起灰蓝 / 纸白两套皮肤**统一**用这一枚官方标（原来各画一种自绘变体）。
 * 位图放 drawable-nodpi，不随密度缩放；这里只做等比缩放 + 居中，
 * 不裁圆角也不描边——标本身自带金框，任何加工都会让它看着不像官方标。
 */
class HiResBadge(context: Context) : View(context) {

    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = true }
    private val dst = RectF()

    private val logo: Bitmap? by lazy {
        runCatching { BitmapFactory.decodeResource(resources, R.drawable.hires_badge) }.getOrNull()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val b = logo ?: return
        // 等比铺满短边，长边居中留白
        val s = minOf(w / b.width, h / b.height)
        val dw = b.width * s
        val dh = b.height * s
        val l = (w - dw) / 2f
        val t = (h - dh) / 2f
        dst.set(l, t, l + dw, t + dh)
        c.drawBitmap(b, null, dst, p)
    }
}

/* ============================ 音质拨轮 ============================ */

/**
 * 音质拨轮：一块凹陷的金属槽里，四个档位像鼓轮一样滚动。
 * 上下拖动切换、松手自动吸附；轻点某一档直接跳过去。
 * 只有 STD / HQ / SQ / HI-RES 四个英文档位，没有多余文字。
 */
class QualityWheel(context: Context) : View(context) {

    var index: Int = 1
        set(v) {
            val i = v.coerceIn(0, maxIndex.coerceAtLeast(0))
            if (field != i) {
                field = i
                if (!dragging) offset = i.toFloat()
                if (!locked) contentDescription = context.getString(R.string.w_quality_current, name(i))
                invalidate()
            }
        }

    var onPick: ((Int) -> Unit)? = null

    /**
     * 锁定（纯本地模式用）：本地文件音质由文件本身决定，拨轮没有意义。
     * 锁定时外观不变，只是不响应触摸、不发出 onPick。
     */
    var locked: Boolean = false
        set(v) {
            if (field != v) {
                field = v
                contentDescription = if (v) context.getString(R.string.w_quality_locked)
                else context.getString(R.string.w_quality_current, name(index))
                invalidate()
            }
        }

    /** 这首歌能到的最高档：更高的档位变灰且不可选 */
    var maxIndex: Int = LABEL_RES.size - 1
        set(v) {
            val m = v.coerceIn(0, LABEL_RES.size - 1)
            if (field != m) {
                field = m
                if (index > m) index = m
                if (offset > m) offset = m.toFloat()
                invalidate()
            }
        }

    companion object {
        private val LABEL_RES = intArrayOf(
            R.string.w_quality_std,
            R.string.w_quality_hq,
            R.string.w_quality_sq,
            R.string.w_quality_hires,
        )
        fun name(i: Int): String =
            App.ctx.getString(LABEL_RES[i.coerceIn(0, LABEL_RES.size - 1)])
    }

    private var offset = 1f
    private var dragging = false
    private var downY = 0f
    private var moved = 0f
    private var startOffset = 0f
    private var lastTick = -1
    private var anim: ValueAnimator? = null
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val indicator = RectF()
    private val clip = Path()
    private val bold = Typeface.create(Typeface.DEFAULT_BOLD, Typeface.BOLD)

    private var grooveShader: Shader? = null
    private var insetShader: Shader? = null
    private var topFadeShader: Shader? = null
    private var bottomFadeShader: Shader? = null
    private var tapTarget: Int? = null

    init {
        isClickable = true
        contentDescription = context.getString(R.string.w_quality_current, name(index))
    }

    private fun itemH(): Float = dp(12.5f).toFloat()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val pad = dp(4f).toFloat()
        val top = pad
        val bottom = h.toFloat() - pad
        grooveShader = LinearGradient(0f, top, 0f, bottom,
            intArrayOf(0xFF666B72.toInt(), 0xFF888D94.toInt(), 0xFFB4B8BE.toInt()),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        insetShader = LinearGradient(0f, top, 0f, top + dp(6f),
            0x77000000.toInt(), 0x00000000, Shader.TileMode.CLAMP)
        topFadeShader = LinearGradient(0f, top, 0f, top + dp(8f),
            0xA63A3E44.toInt(), 0x003A3E44, Shader.TileMode.CLAMP)
        bottomFadeShader = LinearGradient(0f, bottom - dp(8f), 0f, bottom,
            0x003A3E44, 0xA63A3E44.toInt(), Shader.TileMode.CLAMP)
    }

    override fun onDraw(c: Canvas) {
        if (Skin.aqua) {

                    val w = width.toFloat()
                    val h = height.toFloat()
                    if (w <= 0f || h <= 0f) return
                    val pad = dp(4f).toFloat()
                    rect.set(pad, pad, w - pad, h - pad)
                    val rad = dp(9f).toFloat()

                    // 凹槽
                    p.reset()
                    p.isAntiAlias = true
                    p.setShadowLayer(dp(2f).toFloat(), 0f, dp(1f).toFloat(), 0x44000000.toInt())
                    if (UiFlags.flat) {
                        p.shader = null
                        p.color = 0xFF8E939A.toInt()
                    } else {
                        p.shader = grooveShader
                    }
                    c.drawRoundRect(rect, rad, rad, p)
                    p.shader = null
                    p.clearShadowLayer()

                    c.save()
                    clip.reset()
                    clip.addRoundRect(rect, rad, rad, Path.Direction.CW)
                    c.clipPath(clip)

                    // 上暗下亮的凹面
                    p.shader = insetShader
                    c.drawRect(rect.left, rect.top, rect.right, rect.top + dp(6f), p)
                    p.shader = null

                    val cy = h / 2f
                    val ih = itemH()
                    val n = LABEL_RES.size

                    // 中间选择带
                    p.color = 0x18FFFFFF
                    c.drawRect(rect.left, cy - ih / 2f, rect.right, cy + ih / 2f, p)
                    p.color = 0x22000000
                    c.drawRect(rect.left, cy - ih / 2f, rect.right, cy - ih / 2f + 1f, p)
                    c.drawRect(rect.left, cy + ih / 2f - 1f, rect.right, cy + ih / 2f, p)

                    // 档位文字
                    for (i in 0 until n) {
                        val d = i - offset
                        if (abs(d) > 1.6f) continue
                        if (i > maxIndex) {
                            // 超出音源上限：只留一个极淡的影子，提示"没有这一档"
                            p.reset()
                            p.isAntiAlias = true
                            p.typeface = bold
                            p.textAlign = Paint.Align.CENTER
                            p.textSize = dp(10.5f).toFloat()
                            p.color = 0x33FFFFFF
                            c.drawText(context.getString(LABEL_RES[i]), w / 2f, cy + d * ih - (p.ascent() + p.descent()) / 2f, p)
                            continue
                        }
                        val y = cy + d * ih
                        val k = abs(d).coerceAtMost(1f)
                        p.reset()
                        p.isAntiAlias = true
                        p.typeface = bold
                        p.textAlign = Paint.Align.CENTER
                        p.textSize = dp(11f).toFloat() * (1f - 0.16f * k)
                        p.color = if (k < 0.5f) 0xFFFFFFFF.toInt() else 0x99FFFFFF.toInt()
                        if (k < 0.5f) p.setShadowLayer(dp(3f).toFloat(), 0f, dp(1f).toFloat(), 0x88000000.toInt())
                        c.drawText(context.getString(LABEL_RES[i]), w / 2f, y - (p.ascent() + p.descent()) / 2f, p)
                        p.clearShadowLayer()
                    }

                    // 顶部/底部压暗，像鼓轮卷进去
                    p.shader = topFadeShader
                    c.drawRect(rect.left, rect.top, rect.right, rect.top + dp(8f), p)
                    p.shader = bottomFadeShader
                    c.drawRect(rect.left, rect.bottom - dp(8f), rect.right, rect.bottom, p)
                    p.shader = null

                    c.restore()

                    // 左侧 Aqua 指示条
                    p.reset()
                    p.isAntiAlias = true
                    p.color = Skin.AQUA
                    indicator.set(rect.left + dp(1.5f), cy - dp(3.5f), rect.left + dp(3.5f), cy + dp(3.5f))
                    c.drawRoundRect(indicator, dp(1f).toFloat(), dp(1f).toFloat(), p)
    
        } else {

                    val w = width.toFloat()
                    val h = height.toFloat()
                    if (w <= 0f || h <= 0f) return
                    val pad = dp(4f).toFloat()
                    rect.set(pad, pad, w - pad, h - pad)
                    val rad = dp(9f).toFloat()

                    p.reset()
                    p.isAntiAlias = true
                    // 浅灰面 + 1px 描边（没有金属凹槽）
                    p.style = Paint.Style.FILL
                    p.color = Skin.SURFACE
                    c.drawRoundRect(rect, rad, rad, p)
                    p.style = Paint.Style.STROKE
                    p.strokeWidth = dp(1f).toFloat()
                    p.color = Skin.HAIRLINE
                    c.drawRoundRect(rect, rad, rad, p)
                    p.style = Paint.Style.FILL

                    c.save()
                    clip.reset()
                    clip.addRoundRect(rect, rad, rad, Path.Direction.CW)
                    c.clipPath(clip)

                    val cy = h / 2f
                    val ih = itemH()
                    val n = LABEL_RES.size

                    // 中间选择带：极淡的红，只是提示"当前档位"
                    p.color = 0x0AE64040
                    c.drawRect(rect.left, cy - ih / 2f, rect.right, cy + ih / 2f, p)

                    // 档位文字
                    for (i in 0 until n) {
                        val d = i - offset
                        if (abs(d) > 1.6f) continue
                        if (i > maxIndex) {
                            // 超出音源上限：只留一个极淡的影子，提示"没有这一档"
                            p.reset()
                            p.isAntiAlias = true
                            p.typeface = bold
                            p.textAlign = Paint.Align.CENTER
                            p.textSize = dp(10.5f).toFloat()
                            p.color = 0x1F000000
                            c.drawText(context.getString(LABEL_RES[i]), w / 2f, cy + d * ih - (p.ascent() + p.descent()) / 2f, p)
                            continue
                        }
                        val y = cy + d * ih
                        val k = abs(d).coerceAtMost(1f)
                        p.reset()
                        p.isAntiAlias = true
                        p.typeface = bold
                        p.textAlign = Paint.Align.CENTER
                        p.textSize = dp(11f).toFloat() * (1f - 0.16f * k)
                        p.color = if (k < 0.5f) Skin.RED else Skin.TEXT_TERTIARY
                        c.drawText(context.getString(LABEL_RES[i]), w / 2f, y - (p.ascent() + p.descent()) / 2f, p)
                    }

                    c.restore()

                    // 左侧 Aqua 指示条
                    p.reset()
                    p.isAntiAlias = true
                    p.color = Skin.AQUA
                    indicator.set(rect.left + dp(1.5f), cy - dp(3.5f), rect.left + dp(3.5f), cy + dp(3.5f))
                    c.drawRoundRect(indicator, dp(1f).toFloat(), dp(1f).toFloat(), p)
    
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (locked) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (locked) return true
                anim?.cancel()
                dragging = true
                downY = e.y
                startOffset = offset
                moved = 0f
                lastTick = offset.roundToInt()
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = e.y - downY
                moved = maxOf(moved, abs(dy))
                offset = (startOffset - dy / itemH()).coerceIn(0f, maxIndex.toFloat())
                val k = offset.roundToInt()
                if (k != lastTick) {
                    lastTick = k
                    tick()
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!dragging) return true
                dragging = false
                val tap = e.actionMasked == MotionEvent.ACTION_UP && moved < dp(6f)
                val target = if (tap) {
                    // 必须四舍五入：直接 toInt 会把“点在下一行上半部分”截成 0，
                    // 看起来像点了没反应
                    val rel = ((e.y - height / 2f) / itemH()).roundToInt()
                    (offset + rel).roundToInt().coerceIn(0, maxIndex)
                } else {
                    offset.roundToInt().coerceIn(0, maxIndex)
                }
                if (tap) {
                    tapTarget = target
                    if (!performClick()) {
                        tapTarget = null
                        snapTo(target)
                    }
                } else {
                    snapTo(target)
                }
                return true
            }
        }
        return true
    }

    private fun snapTo(target: Int) {
        anim?.cancel()
        val from = offset
        anim = ValueAnimator.ofFloat(from, target.toFloat()).apply {
            duration = Motion.duration(150L)
            addUpdateListener {
                offset = it.animatedValue as Float
                invalidate()
            }
            start()
        }
        if (target != index) {
            index = target
            if (target != lastTick) {
                lastTick = target
                tick()
            }
            onPick?.invoke(target)
        }
    }

    override fun onDetachedFromWindow() {
        anim?.cancel()
        anim = null
        super.onDetachedFromWindow()
    }

    /** 读屏/键盘触发时：顺序切到下一档；拖动仍走 onTouchEvent */
    override fun performClick(): Boolean {
        if (locked || !isEnabled) return false
        super.performClick()
        val target = tapTarget
        tapTarget = null
        if (target != null) snapTo(target) else snapTo((index + 1).coerceAtMost(maxIndex))
        return true
    }

    /** 每滚过一格，给一次机械"咔哒" */
    private fun tick() {
        try { performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK) } catch (t: Throwable) { }
    }
}

/* ============================ 白瓷卡片容器 ============================ */

/** 把列表装进白瓷圆角卡片里（内容区留出卡片阴影边距） */
@SuppressLint("ViewConstructor") // 代码构造，无 XML 布局
class CardHost(context: Context, radiusDp: Float = 2f) : android.widget.FrameLayout(context) {
    init {
        background = Skin.card(context, radiusDp)
        val pad = dp(7f)
        setPadding(pad, pad, pad, pad)
    }
}

/* ============================ Aqua 胶囊按钮 ============================ */

class SkeuButton(context: Context) : View(context) {

    var text: String = ""
    var icon: Int = 0
        set(v) {
            field = v
            // 只有图标的圆形键在读屏里原本是"未标记的按钮"
            if (contentDescription == null) contentDescription = Icons.label(v)
            invalidate()
        }
    var radiusDp = Design.Radius.L
    var iconSizeDp = 18f
    var textSizeSp = Design.Type.BODY
    var primary = false          // Aqua 蓝主按钮
        set(v) {
            if (field != v) {
                field = v
                rebuildShaders()
                invalidate()
            }
        }
    var danger = false           // 红色（退出等破坏性操作）
        set(v) {
            if (field != v) {
                field = v
                rebuildShaders()
                invalidate()
            }
        }
    var circle = false           // 圆形金属键（只有图标，没有文字）
    var onClick: (() -> Unit)? = null

    private var press = false
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val clip = Path()
    private val bold = Typeface.create(Typeface.DEFAULT_BOLD, Typeface.BOLD)
    private var fillShader: Shader? = null
    private var glossShader: Shader? = null

    init {
        isClickable = true
    }

    override fun setEnabled(enabled: Boolean) {
        if (isEnabled == enabled) return
        super.setEnabled(enabled)
        // 自绘按钮没有系统 enabled 态：用整体透明度 + 禁用点击，保持所有主题一致
        alpha = if (enabled) 1f else 0.42f
        isClickable = enabled
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildShaders()
    }

    private fun rebuildShaders() {
        if (width <= 0 || height <= 0) return
        val top0 = if (primary) 0xFF6FA3EC.toInt() else if (danger) 0xFFE48170.toInt() else 0xFFFFFFFF.toInt()
        val bot0 = if (primary) 0xFF2E62B8.toInt() else if (danger) 0xFFB33A22.toInt() else 0xFFE2E4E7.toInt()
        val top = if (press) shade(top0, 0.16f) else top0
        val bot = if (press) shade(bot0, 0.05f) else bot0
        val pad = dp(4f).toFloat()
        val topY = pad
        val bottomY = height.toFloat() - pad
        fillShader = LinearGradient(0f, topY, 0f, bottomY, intArrayOf(top, bot), null, Shader.TileMode.CLAMP)
        val half = topY + (bottomY - topY) * 0.5f
        glossShader = LinearGradient(0f, topY, 0f, half,
            0x59FFFFFF.toInt(), 0x00FFFFFF.toInt(), Shader.TileMode.CLAMP)
    }

    override fun onDraw(c: Canvas) {
        if (Skin.aqua) {

                    val w = width.toFloat()
                    val h = height.toFloat()
                    if (w <= 0f || h <= 0f) return
                    val pad = dp(4f).toFloat()
                    rect.set(pad, pad, w - pad, h - pad)
                    val rad = if (circle) rect.height() / 2f else dp(radiusDp).toFloat()

                    var top = 0xFFFFFFFF.toInt()
                    var bot = 0xFFE2E4E7.toInt()
                    var line = 0xFF9EA2A8.toInt()
                    var ink = Skin.INK
                    val inkShadow = 0x55FFFFFF.toInt()
                    if (primary) {
                        top = 0xFF6FA3EC.toInt()
                        bot = 0xFF2E62B8.toInt()
                        line = 0xFF2A569E.toInt()
                        ink = 0xFFFFFFFF.toInt()
                    } else if (danger) {
                        top = 0xFFE48170.toInt()
                        bot = 0xFFB33A22.toInt()
                        line = 0xFF8F2C18.toInt()
                        ink = 0xFFFFFFFF.toInt()
                    }
                    if (press) {
                        top = shade(top, 0.16f)
                        bot = shade(bot, 0.05f)
                    }

                    p.reset()
                    p.isAntiAlias = true
                    p.setShadowLayer(dp(2.5f).toFloat(), 0f, dp(1.5f).toFloat(), 0x44000000.toInt())
                    if (UiFlags.flat) {
                        p.shader = null
                        p.color = bot
                    } else {
                        p.shader = fillShader
                    }
                    c.drawRoundRect(rect, rad, rad, p)
                    p.shader = null
                    p.clearShadowLayer()

                    c.save()
                    clip.reset()
                    clip.addRoundRect(rect, rad, rad, Path.Direction.CW)
                    c.clipPath(clip)
                    if (!UiFlags.flat) {
                        p.shader = glossShader
                        c.drawRect(rect.left, rect.top, rect.right, rect.top + rect.height() * 0.5f, p)
                        p.shader = null
                    }
                    c.restore()

                    p.style = Paint.Style.STROKE
                    p.strokeWidth = dp(1f).toFloat()
                    p.color = line
                    c.drawRoundRect(rect, rad, rad, p)
                    p.style = Paint.Style.FILL

                    val iconSize = dp(iconSizeDp).toFloat()
                    if (icon != 0 && text.isEmpty()) {
                        Icons.draw(c, p, icon, w / 2f, h / 2f, iconSize, ink)
                    } else if (icon != 0) {
                        p.textSize = sp(textSizeSp)
                        p.typeface = bold
                        val tw = p.measureText(text)
                        val gap = dp(6f).toFloat()
                        val total = tw + gap + iconSize
                        val startX = (w - total) / 2f
                        Icons.draw(c, p, icon, startX + iconSize / 2f, h / 2f, iconSize, ink)
                        p.reset()
                        p.isAntiAlias = true
                        p.textSize = sp(textSizeSp)
                        p.typeface = bold
                        p.color = ink
                        p.setShadowLayer(dp(0.6f).toFloat(), 0f, -dp(0.7f).toFloat(), inkShadow)
                        c.drawText(text, startX + iconSize + gap, h / 2f - (p.ascent() + p.descent()) / 2f, p)
                        p.clearShadowLayer()
                    } else if (text.isNotEmpty()) {
                        p.reset()
                        p.isAntiAlias = true
                        p.textSize = sp(textSizeSp)
                        p.typeface = bold
                        p.textAlign = Paint.Align.CENTER
                        p.color = ink
                        p.setShadowLayer(dp(0.6f).toFloat(), 0f, -dp(0.7f).toFloat(), inkShadow)
                        c.drawText(text, w / 2f, h / 2f - (p.ascent() + p.descent()) / 2f, p)
                        p.clearShadowLayer()
                    }
    
        } else {

                    val w = width.toFloat()
                    val h = height.toFloat()
                    if (w <= 0f || h <= 0f) return
                    val pad = dp(2f).toFloat()
                    rect.set(pad, pad, w - pad, h - pad)
                    val rad = if (circle) rect.height() / 2f else dp(radiusDp).toFloat()

                    p.reset()
                    p.isAntiAlias = true
                    p.style = Paint.Style.FILL

                    var ink = 0
                    if (Skin.dark) {
                        // 深色主题：抬起面 + 强调色主按钮，不能再套纸白那套黑字。
                        // 深色下纯色块会“浮不起来”，用环境黑阴影 + 顶边冷高光补回厚度。
                        p.setShadowLayer(dp(3f).toFloat(), 0f, dp(1.5f).toFloat(), 0x66000000.toInt())
                        if (primary) {
                            p.color = if (press) shade(Skin.accent, 0.86f) else Skin.accent
                            c.drawRoundRect(rect, rad, rad, p)
                            ink = 0xFFFFFFFF.toInt()
                        } else if (danger) {
                            p.color = if (press) 0xFF7E2723.toInt() else 0xFF9B302B.toInt()
                            c.drawRoundRect(rect, rad, rad, p)
                            ink = 0xFFFFFFFF.toInt()
                        } else {
                            p.color = if (press) 0xFF303743.toInt() else 0xFF262B33.toInt()
                            c.drawRoundRect(rect, rad, rad, p)
                            ink = Skin.INK
                        }
                        p.clearShadowLayer()
                        // 顶边 1px 冷高光，抵消深色面“糊成一块”的观感
                        p.style = Paint.Style.FILL
                        p.color = 0x18FFFFFF
                        c.drawRect(rect.left + rad * 0.55f, rect.top + dp(1f),
                            rect.right - rad * 0.55f, rect.top + dp(2f), p)
                        if (!primary && !danger) {
                            p.style = Paint.Style.STROKE
                            p.strokeWidth = dp(1f).toFloat()
                            p.color = 0xFF3A404A.toInt()
                            c.drawRoundRect(rect, rad, rad, p)
                            p.style = Paint.Style.FILL
                        }
                    } else {
                        // 纸面主题：主按钮实心黑，其余无底色
                        if (primary) {
                            p.color = if (press) 0xFF2A2A2A.toInt() else 0xFF141414.toInt()
                            c.drawRoundRect(rect, rad, rad, p)
                            ink = 0xFFFFFFFF.toInt()
                        } else if (danger) {
                            if (press) {
                                p.color = 0x14000000
                                c.drawRoundRect(rect, rad, rad, p)
                            }
                            ink = Skin.DANGER_TEXT
                        } else {
                            if (press) {
                                p.color = 0x0F000000
                                c.drawRoundRect(rect, rad, rad, p)
                            }
                            ink = Skin.INK
                        }
                    }

                    val iconSize = dp(iconSizeDp).toFloat()
                    if (icon != 0 && text.isEmpty()) {
                        Icons.draw(c, p, icon, w / 2f, h / 2f, iconSize, ink)
                    } else if (icon != 0) {
                        p.textSize = sp(textSizeSp)
                        p.typeface = Typeface.DEFAULT
                        val tw = p.measureText(text)
                        val gap = dp(6f).toFloat()
                        val startX = (w - (tw + gap + iconSize)) / 2f
                        Icons.draw(c, p, icon, startX + iconSize / 2f, h / 2f, iconSize, ink)
                        p.reset()
                        p.isAntiAlias = true
                        p.textSize = sp(textSizeSp)
                        p.typeface = Typeface.DEFAULT
                        p.color = ink
                        c.drawText(text, startX + iconSize + gap, h / 2f - (p.ascent() + p.descent()) / 2f, p)
                    } else if (text.isNotEmpty()) {
                        p.reset()
                        p.isAntiAlias = true
                        p.textSize = sp(textSizeSp)
                        p.typeface = Typeface.DEFAULT
                        p.textAlign = Paint.Align.CENTER
                        p.color = ink
                        c.drawText(text, w / 2f, h / 2f - (p.ascent() + p.descent()) / 2f, p)
                    }
    
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                press = true
                if (Skin.aqua) rebuildShaders()
                invalidate()
                Motion.press(this, true)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val up = e.actionMasked == MotionEvent.ACTION_UP
                press = false
                if (Skin.aqua) rebuildShaders()
                invalidate()
                Motion.press(this, false)
                // 手指滑出控件再松开不算点击，避免误触
                if (up && e.x >= 0 && e.y >= 0 && e.x <= width && e.y <= height) performClick()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        if (!isEnabled) return false
        super.performClick()
        Motion.tick(this)
        onClick?.invoke()
        return true
    }

}

/* ============================ 红心按钮 ============================ */

/** 嵌在铝板上的金属红心指示灯：点亮时发红光，点击有一下心跳 */
class HeartButton(context: Context) : View(context) {

    var liked: Boolean = false
        set(v) {
            if (field == v) return
            field = v
            contentDescription = if (v) context.getString(R.string.w_heart_unlike)
            else context.getString(R.string.w_heart_like)
            invalidate()
        }
    var onClick: (() -> Unit)? = null

    private var press = false
    private var pop = 0f
    private var beat: ValueAnimator? = null
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private var faceShader: Shader? = null

    init {
        isClickable = true
        contentDescription = context.getString(R.string.w_heart_like)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val cx = w / 2f
        val cy = h / 2f
        val r = min(w.toFloat(), h.toFloat()) / 2f - dp(2f)
        faceShader = RadialGradient(cx - r * 0.3f, cy - r * 0.35f, r * 1.6f,
            intArrayOf(0xFFFFFFFF.toInt(), 0xFFD7D9DD.toInt(), 0xFFA9AEB5.toInt()),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
    }

    fun popBeat() {
        beat?.cancel()
        beat = ValueAnimator.ofFloat(0f, 1f, 0f).apply {
            duration = 280
            addUpdateListener { pop = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        beat?.cancel()
        beat = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(c: Canvas) {
        if (Skin.aqua) {

                    val w = width.toFloat()
                    val h = height.toFloat()
                    if (w <= 0f || h <= 0f) return
                    val cx = w / 2f
                    val cy = h / 2f
                    val r = min(w, h) / 2f - dp(2f)
                    val scale = 1f + 0.1f * pop

                    p.reset()
                    p.isAntiAlias = true
                    p.setShadowLayer(dp(3f).toFloat(), 0f, dp(2f).toFloat(), 0x66000000.toInt())
                    if (UiFlags.flat) {
                        p.shader = null
                        p.color = 0xFFE3E5E8.toInt()
                    } else {
                        p.shader = faceShader
                    }
                    c.drawCircle(cx, cy, r, p)
                    p.shader = null
                    p.clearShadowLayer()

                    p.style = Paint.Style.STROKE
                    p.strokeWidth = dp(1f).toFloat()
                    p.color = 0xFF8A8F97.toInt()
                    c.drawCircle(cx, cy, r, p)
                    p.style = Paint.Style.FILL

                    val color = if (liked) 0xFFD93B33.toInt() else 0xFF868C95.toInt()
                    if (liked) p.setShadowLayer(dp(6f).toFloat(), 0f, 0f, 0x77FF3B30.toInt())
                    Icons.draw(c, p, Icons.HEART, cx, cy, dp(15f).toFloat() * scale, color)
                    p.clearShadowLayer()

                    if (press) {
                        p.color = 0x22000000.toInt()
                        c.drawCircle(cx, cy, r, p)
                    }
    
        } else {

                    val w = width.toFloat()
                    val h = height.toFloat()
                    if (w <= 0f || h <= 0f) return
                    val cx = w / 2f
                    val cy = h / 2f
                    val r = min(w, h) / 2f - dp(2f)
                    val scale = 1f + 0.1f * pop

                    p.reset()
                    p.isAntiAlias = true
                    p.style = Paint.Style.FILL
                    // 无底色：只在按下时给一块 6% 黑；红心用播放红，其余 86% 黑
                    if (press) {
                        p.color = 0x0F000000
                        c.drawCircle(cx, cy, r, p)
                    }
                    val color = if (liked) Skin.RED else Skin.INK
                    Icons.draw(c, p, Icons.HEART, cx, cy, dp(21f).toFloat() * scale, color)
    
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { press = true; invalidate(); return true }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val up = e.actionMasked == MotionEvent.ACTION_UP
                press = false
                invalidate()
                if (up && e.x >= 0 && e.y >= 0 && e.x <= width && e.y <= height) {
                    performClick()
                }
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        try { performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK) } catch (t: Throwable) { }
        onClick?.invoke()
        return true
    }

}

/* ============================ 黑胶唱盘 ============================ */

/**
 * 全部交互都落在唱片机本体上，没有任何独立播放控件：
 *  · 单击唱片 → 播放 / 暂停
 *  · 左右滑动唱片 → 上一首 / 下一首（唱片滑出滑入动画）
 *  · 拖动唱针 → 擦洗进度（像把唱针放到唱片某处）
 */
class TurntableView(context: Context) : View(context) {

    interface Listener {
        fun onScrubStart()
        fun onScrubTo(ms: Long)
        fun onScrubEnd(ms: Long)
        fun onTap()
        fun onSwitch(dir: Int)   // 1 = 下一首, -1 = 上一首

        /** 手指带动唱片的角速度（度/秒），擦洗音效按它决定爆豆密度 */
        fun onScrubSpin(degPerSec: Float) { }


        /** 长按唱片（按住不动）：进当前歌曲的专辑页 */
        fun onLongPress() { }
    }

    var listener: Listener? = null
    var positionProvider: (() -> Long)? = null

    var cover: Bitmap? = null
        set(v) {
            if (field === v) { invalidate(); return }
            field = v
            shader = v?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
            coverFade?.cancel()
            if (v != null) {
                // 新封面淡入，避免抽纸动画里“啪”地换一张图
                coverAlpha = 0f
                coverFade = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 180L
                    interpolator = DecelerateInterpolator(1.4f)
                    addUpdateListener {
                        coverAlpha = it.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            } else {
                coverAlpha = 1f
            }
            invalidate()
        }

    /** 无封面时显示的首字（歌名第一个字），比一块纯黑圆片更像唱片标签 */
    var placeholder: String = ""
        set(v) { if (field != v) { field = v; invalidate() } }

    private var shader: BitmapShader? = null
    private var coverAlpha = 1f
    private var coverFade: ValueAnimator? = null

    /** 盘体/音槽预渲染缓存：旋转对称，整块盘每帧只需 drawBitmap + 一次旋转 */
    private var discCache: Bitmap? = null
    private var discCacheKey = 0

    /* ---------- 唱片（转盘）---------- */

    /** 唱片角度（度） */
    private var angle = 0f

    /** 当前角速度（度/毫秒）：皮带传动有惯性，不会瞬间启停 */
    private var spinRate = 0f

    private var wantSpin = false
    private var spinPaused = false
    private var lastFrameAt = 0L
    private var clockMs = 0f

    /* ---------- 唱臂 ---------- */

    /** 针尖在音频里的相对位置：0 = 外圈（开头），1 = 内圈（结尾） */
    private var armT = 0f
    private var armTTarget = 0f

    /** 抬臂量：0 = 针尖落在盘面，1 = 完全抬起；允许轻微越界做落针回弹 */
    private var lift = 1f
    private var liftTarget = 1f
    private var liftAnim: ValueAnimator? = null

    private var progressMs = 0L
    private var totalMs = 0L

    private val mtx = Matrix()
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val rect = RectF()
    private val bold = Typeface.create(Typeface.DEFAULT_BOLD, Typeface.BOLD)

    private var switchAnim: ValueAnimator? = null
    private var switchTilt = 0f
    private var switchScale = 1f
    /** 抽纸动画：竖向偏移 */
    private var offsetY = 0f

    private enum class Mode { NONE, DISC, ARM }

    private var mode = Mode.NONE
    private var switching = false

    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var dragDx = 0f
    private var dragDy = 0f
    private var lastX = 0f

    /* 长按：按住唱片不动 = 进专辑页 */
    private var longFired = false
    private val ui = Handler(Looper.getMainLooper())
    private val longPress = Runnable {
        longFired = true
        try { performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS) } catch (t: Throwable) { }
        listener?.onLongPress()
    }

    // 擦洗
    private var scrubbing = false
    private var armScrubStarted = false
    private var lastTouchAngle = 0f
    private var lastTouchAt = 0L
    private var scrubDegPerSec = 0f
    private var totalDelta = 0f
    private var baseMs = 0L
    private var baseAngle = 0f
    private var scrubMs = 0L

    var maxSizeDp = 250f
    var durationMs = 0L

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val cap = dp(maxSizeDp)
        val size = minOf(android.view.View.MeasureSpec.getSize(wSpec), cap)
        setMeasuredDimension(size, size)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        cancelLift()
        lift = 1f
        liftTarget = 1f
        armT = armTTarget
        lastFrameAt = 0L
        invalidate()
    }

    override fun onDetachedFromWindow() {
        cancelLift()
        switchAnim?.cancel()
        coverFade?.cancel()
        coverFade = null
        discCache?.recycle()
        discCache = null
        discCacheKey = 0
        ui.removeCallbacks(longPress)
        lastFrameAt = 0L
        // 页面被切走时若还停在"擦洗中"，补一次收尾，避免计时器永久停摆
        if (scrubbing) {
            scrubbing = false
            listener?.onScrubEnd(-1L)
        }
        super.onDetachedFromWindow()
    }

    /* ---------- 播放状态 ---------- */

    fun spin(on: Boolean) {
        wantSpin = on
        spinPaused = false
        lastFrameAt = 0L
        // 真机：按下播放 = 抬臂杆放下、针尖落到盘面；暂停 = 抬臂、盘停。
        // 擦洗中不动抬臂——手正按着唱片，针必须在槽里
        if (!scrubbing) liftTo(if (on) 0f else 1f)
        invalidate()
    }

    fun pauseSpin() {
        spinPaused = true
        lastFrameAt = 0L
    }

    fun resumeSpin() {
        spinPaused = false
        lastFrameAt = 0L
        invalidate()
    }

    /**
     * 播放进度 → 唱臂位置（真实唱机随音槽由外向内缓慢移动）。
     * 页面计时器每 250ms 推一次，这里只记目标值，实际移动由帧循环平滑。
     */
    fun setProgress(ms: Long, total: Long) {
        if (total <= 0) return
        totalMs = total
        durationMs = total
        progressMs = ms.coerceIn(0L, total)
        if (scrubbing) return
        armTTarget = (progressMs.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f)
        if (!wantSpin) {
            // 暂停时不做补间：用户点到哪儿，唱臂就停在哪儿
            armT = armTTarget
        }
        invalidate()
    }

    private fun cancelLift() {
        liftAnim?.cancel()
        liftAnim = null
    }

    /**
     * 抬臂 / 放针。落针用回弹插值（针尖触到盘面会"顿"一下），
     * 抬臂则干脆利落地抬起——和真机的升降杆手感一致。
     */
    private fun liftTo(target: Float) {
        if (abs(target - liftTarget) < 0.002f) return
        liftTarget = target
        cancelLift()
        val dropping = target < 0.5f
        liftAnim = ValueAnimator.ofFloat(lift, target).apply {
            duration = if (dropping) 340 else 260
            interpolator = if (dropping) OvershootInterpolator(1.5f)
            else DecelerateInterpolator(1.7f)
            addUpdateListener {
                lift = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    /* ---------- 帧循环 ---------- */

    /**
     * 每个绘制帧推进一次物理量。返回 true 表示还需要下一帧。
     *
     * 唱片用"皮带传动"模型：起转约 0.35s、刹车约 0.9s，比直接线性转动像真机；
     * 另外叠一点 33⅓ 转的 wow & flutter（±0.4%，0.55Hz），转动时才有"活着"的感觉。
     */
    private fun tick(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (lastFrameAt == 0L) {
            lastFrameAt = now
            return true
        }
        val dt = (now - lastFrameAt).coerceIn(0L, 64L)
        lastFrameAt = now
        if (dt <= 0L) return true
        clockMs += dt

        val target = if (scrubbing || spinPaused || !wantSpin) 0f else SPIN_DEG_PER_MS
        // 加速时间常数 130ms，减速 520ms（转盘惯量）
        val tau = if (target > spinRate) 130f else 520f
        spinRate += (target - spinRate) * (1f - exp(-dt / tau))
        if (target == 0f && spinRate < 0.0004f) spinRate = 0f

        if (!scrubbing) {
            val ratio = if (SPIN_DEG_PER_MS > 0f) (spinRate / SPIN_DEG_PER_MS).coerceIn(0f, 1f) else 0f
            val flutter = 1f + ratio * (
                0.004f * sin(clockMs * 0.003456f) +      // 0.55Hz 偏心
                0.0012f * sin(clockMs * 0.0459f)          // 7.3Hz 电机纹波
                )
            angle = (angle + spinRate * dt * flutter) % 360f
            if (angle < 0f) angle += 360f
        }

        // 唱臂缓慢内移：真机 4 分钟才走几度，肉眼几乎察觉不到，但确实在动
        val armMoving = abs(armTTarget - armT) > 0.0003f
        if (armMoving && !scrubbing) {
            armT += (armTTarget - armT) * (1f - exp(-dt / 700f))
            if (abs(armTTarget - armT) < 0.0004f) armT = armTTarget
        }

        return (wantSpin && !spinPaused) || spinRate > 0.001f || armMoving || scrubbing ||
            liftAnim?.isRunning == true
    }

    /* ---------- 手势 ---------- */

    private fun discRadius(): Float = min(width, height) / 2f - dp(10f)

    private fun touchAngle(x: Float, y: Float): Float {
        val cx = width / 2f
        val cy = height / 2f
        return Math.toDegrees(atan2((y - cy).toDouble(), (x - cx).toDouble()).toDouble()).toFloat()
    }

    /** 唱针命中区域：整条手臂 + 唱头 + 转轴座 */
    private fun hitArm(x: Float, y: Float): Boolean {
        val g = armGeometry()
        val px = g[0]; val py = g[1]; val tx = g[2]; val ty = g[3]
        if (distToSegment(x, y, px, py, tx, ty) < dp(16f)) return true
        if (sqrt((x - tx) * (x - tx) + (y - ty) * (y - ty)) < dp(22f)) return true
        if (sqrt((x - px) * (x - px) + (y - py) * (y - py)) < dp(24f)) return true
        return false
    }

    private fun distToSegment(x: Float, y: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val dx = x2 - x1
        val dy = y2 - y1
        val len2 = dx * dx + dy * dy
        if (len2 <= 0f) return sqrt((x - x1) * (x - x1) + (y - y1) * (y - y1))
        var t = ((x - x1) * dx + (y - y1) * dy) / len2
        t = t.coerceIn(0f, 1f)
        val px = x1 + t * dx
        val py = y1 + t * dy
        return sqrt((x - px) * (x - px) + (y - py) * (y - py))
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (switching) return true
        val cx = width / 2f
        val cy = height / 2f
        val r = discRadius()

        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val dx = e.x - cx
                val dy = e.y - cy
                if (dx * dx + dy * dy > r * r) return false
                downX = e.x
                downY = e.y
                downAt = SystemClock.uptimeMillis()
                dragDx = 0f
                lastX = e.x
                if (hitArm(e.x, e.y)) {
                    mode = Mode.ARM
                    // 按下时不动：轻点唱针仍然是播放/暂停，只有真的转动才擦洗
                    scrubbing = false
                    armScrubStarted = false
                    totalDelta = 0f
                    scrubDegPerSec = 0f
                    lastTouchAngle = touchAngle(e.x, e.y)
                    lastTouchAt = e.eventTime
                } else {
                    mode = Mode.DISC
                }
                longFired = false
                ui.removeCallbacks(longPress)
                ui.postDelayed(longPress, LONG_PRESS_MS)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                // 手指一移动就不算长按（擦洗 / 抽纸切歌都要靠移动）
                if (abs(e.x - downX) > dp(10f) || abs(e.y - downY) > dp(10f)) ui.removeCallbacks(longPress)
                when (mode) {
                    Mode.ARM -> {
                        val a = touchAngle(e.x, e.y)
                        var d = a - lastTouchAngle
                        if (d > 180f) d -= 360f
                        if (d < -180f) d += 360f
                        totalDelta += d
                        lastTouchAngle = a
                        // 角速度：手指真实转速，直接决定爆豆声的密度
                        val dtMs = (e.eventTime - lastTouchAt).coerceAtLeast(1L)
                        lastTouchAt = e.eventTime
                        val inst = (d / dtMs) * 1000f
                        scrubDegPerSec = scrubDegPerSec * 0.55f + inst * 0.45f
                        if (!armScrubStarted) {
                            // 3° 以内视为手指抖动，不算擦洗
                            if (abs(totalDelta) < 3f) return true
                            armScrubStarted = true
                            scrubbing = true
                            baseAngle = angle - totalDelta
                            baseMs = positionProvider?.invoke() ?: 0L
                            if (totalMs <= 0) totalMs = durationMs
                            pauseSpin()
                            // 手按住唱片：针落回槽里
                            liftTo(0f)
                            listener?.onScrubStart()
                        }
                        angle = baseAngle + totalDelta
                        scrubMs = if (durationMs > 0)
                            (baseMs + totalDelta / 360f * durationMs).toLong().coerceIn(0, durationMs) else 0L
                        // 唱臂跟着音槽走（拖的是唱片，针只沿槽内移）
                        if (durationMs > 0) {
                            armT = (scrubMs.toDouble() / durationMs.toDouble()).toFloat().coerceIn(0f, 1f)
                            armTTarget = armT
                        }
                        listener?.onScrubSpin(scrubDegPerSec)
                        listener?.onScrubTo(scrubMs)
                        invalidate()
                    }
                    Mode.DISC -> {
                        dragDx = e.x - downX
                        dragDy = e.y - downY
                        // 只认竖向：抽纸式跟手
                        offsetY = dragDy * 0.62f
                        lastX = e.x
                        invalidate()
                    }
                    Mode.NONE -> { }
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                ui.removeCallbacks(longPress)
                // 长按已经生效：这一下完全让给长按，不再补一次点击/切歌
                if (longFired) {
                    longFired = false
                    mode = Mode.NONE
                    offsetY = 0f
                    resumeSpin()
                    invalidate()
                    return true
                }
                when (mode) {
                    Mode.ARM -> {
                        // 起手点在唱针上就只做"擦洗/播放暂停"，不做切歌判断：
                        // 唱臂现在在盘面外侧，横向一拨很容易被误判成滑歌
                        if (!armScrubStarted) {
                            // 没转动过 = 轻点：播放 / 暂停。
                            // 不再限制 400ms：350~620ms 松手原来什么都不发生，
                            // 用户只会觉得"点了没反应"。真正的长按已由 longFired 分支消费。
                            performClick()
                            resumeSpin()
                        } else {
                            val started = armScrubStarted
                            armScrubStarted = false
                            scrubbing = false
                            if (started) {
                                if (e.actionMasked == MotionEvent.ACTION_UP) listener?.onScrubEnd(scrubMs)
                                else listener?.onScrubEnd(-1L)
                            }
                            resumeSpin()
                        }
                    }
                    Mode.DISC -> {
                        val moved = sqrt((e.x - downX) * (e.x - downX) + (e.y - downY) * (e.y - downY))
                        val dy = e.y - downY
                        if (abs(dy) > dp(52f) && abs(dy) > abs(dragDx) * 1.2f) {
                            // 上滑 = 下一首，下滑 = 上一首（抽纸方向）
                            animateSwitch(if (dy < 0f) 1 else -1)
                        } else if (moved < dp(12f)) {
                            springBack()
                            performClick()
                        } else {
                            springBack()
                        }
                    }
                    Mode.NONE -> { }
                }
                mode = Mode.NONE
                invalidate()
                return true
            }
        }
        return true
    }

    /** 轻点：立即播放/暂停（不做双击识别，那会引入 150ms 延迟） */
    private fun handleTap() {
        try {
            performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        } catch (t: Throwable) {
        }
        listener?.onTap()
    }

    override fun performClick(): Boolean {
        super.performClick()
        handleTap()
        return true
    }

    /** 松手回弹：没到切歌阈值就原路弹回 */
    private fun springBack() {
        val fy = offsetY
        if (abs(fy) < 0.5f) {
            offsetY = 0f
            return
        }
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 200
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener {
                val k = it.animatedValue as Float
                offsetY = fy * (1f - k)
                invalidate()
            }
            start()
        }
    }

    /**
     * 切歌动画：像从盒子里抽一张纸。
     *
     * 上一首/下一首 = 把当前这张**抽出去**（沿手指方向滑出、轻微缩小变淡），
     * 新的一张从**反方向**稳稳推进来（三次缓出落位，不带回弹）。
     * 缓动用 0.22,1 → 0.22,1 的贝塞尔：起手快、收尾慢，没有"啪"的一下顿挫。
     *
     * [dir] 1 = 下一首，-1 = 上一首；[vertical] true 时走 Y 轴（上滑/下滑）。
     */
    private fun animateSwitch(dir: Int) {
        try { performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK) } catch (t: Throwable) { }
        switching = true
        switchAnim?.cancel()
        val far = height.toFloat() * 1.06f
        val sy = offsetY
        var switched = false
        switchAnim = ValueAnimator.ofFloat(0f, 2f).apply {
            duration = 560
            interpolator = PathInterpolator(0.22f, 1f, 0.22f, 1f)
            addUpdateListener {
                val t = it.animatedValue as Float
                if (t <= 1f) {
                    // 抽出去：smoothstep，起手顺滑
                    val k = t * t * (3f - 2f * t)
                    offsetY = sy - dir * far * k
                    switchScale = 1f - 0.07f * k
                    switchTilt = -dir * 3.5f * k
                    alpha = 1f - 0.86f * k
                } else {
                    if (!switched) {
                        switched = true
                        listener?.onSwitch(dir)
                    }
                    // 推进来：三次缓出，稳稳落位
                    val k = t - 1f
                    val inv = 1f - k
                    val eased = 1f - inv * inv * inv
                    offsetY = dir * far * (1f - eased)
                    switchScale = 0.93f + 0.07f * eased
                    switchTilt = dir * 3.5f * (1f - eased) * 0.5f
                    alpha = 0.14f + 0.86f * k
                }
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    offsetY = 0f
                    switchTilt = 0f
                    switchScale = 1f
                    alpha = 1f
                    switching = false
                    invalidate()
                }
            })
            start()
        }
    }

    /* ---------- 绘制 ---------- */

    /**
     * 唱臂几何：轴心 [0,1]、针尖 [2,3]、单位方向 [4,5]、臂长 [6]。
     *
     * 真机的唱臂是**定长**的，走动的是"针尖落在哪条槽"：外圈 → 内圈。
     * 所以这里不解三角形近似，直接用余弦定理反算摆角：
     *   cosα = (d² + L² − R²) / (2dL)
     * 其中 d = 轴心到盘心距离、L = 臂长、R = 当前针尖半径。
     * armT = 0 落在 0.86r（导入槽），armT = 1 落在 0.40r（导出槽，标签外沿）。
     */
    private fun armGeometry(): FloatArray {
        val pad = dp(10f).toFloat()
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f - pad
        // 轴心在唱片外侧的右上角（真机臂座不在盘面上）
        val px = cx + r * 0.93f
        val py = cy - r * 0.80f
        val ux = cx - px
        val uy = cy - py
        val d = sqrt(ux * ux + uy * uy)
        val len = r * 0.95f
        val tipR = r * (0.86f - 0.46f * armT)
        val cosA = ((d * d + len * len - tipR * tipR) / (2f * d * len)).coerceIn(-1f, 1f)
        val a = acos(cosA)
        // 基准方向 = 轴心指向盘心；向盘的右下侧偏转 a
        val bx = ux / d
        val by = uy / d
        val ca = cos(a)
        val sa = sin(a)
        val dx = bx * ca + by * sa
        val dy = -bx * sa + by * ca
        return floatArrayOf(px, py, px + dx * len, py + dy * len, dx, dy, len)
    }

    /** 把不随角度变化的盘体和音槽画进一张缓存位图 */
    private fun discBitmap(r: Float): Bitmap {
        val pad = dp(2f).toFloat()
        val size = ceil((r + pad) * 2f).toInt().coerceAtLeast(16)
        if (discCache != null && discCacheKey == size) return discCache!!
        discCache?.recycle()
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val cv = Canvas(bmp)
        val q = Paint(Paint.ANTI_ALIAS_FLAG)
        val mid = size / 2f
        q.style = Paint.Style.FILL
        q.color = 0xFF141416.toInt()
        cv.drawCircle(mid, mid, r, q)
        q.style = Paint.Style.STROKE
        q.strokeWidth = dp(1f).toFloat()
        q.color = 0x8C000000.toInt()
        cv.drawCircle(mid, mid, r, q)
        q.strokeWidth = dp(0.5f).toFloat()
        q.color = 0x09FFFFFF
        val gap = dp(1.6f)
        var rr = r - dp(4f)
        while (rr > r * 0.43f) {
            cv.drawCircle(mid, mid, rr, q)
            rr -= gap
        }
        discCache = bmp
        discCacheKey = size
        return bmp
    }

    /** 无封面时盘心标签：歌名首字；没有首字就画一个音符，避免一整块空白 */
    private fun drawLabelPlaceholder(c: Canvas, cx: Float, cy: Float, lr: Float) {
        val ph = placeholder.firstOrNull()?.toString()?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.w_vinyl_placeholder_note)
        // 复用 Paint：整块 reset，避免上一帧唱臂的阴影/Shader/笔宽留在文字上
        p.reset()
        p.isAntiAlias = true
        p.alpha = 255
        p.style = Paint.Style.FILL
        p.color = if (UiFlags.flat) 0xFF6B7079.toInt() else 0xB3FFFFFF.toInt()
        p.typeface = bold
        // 字放在轴孔上方：直接画在圆心会被中心轴白点切断，看起来像重影
        p.textSize = (lr * 0.40f).coerceIn(sp(11f), sp(22f))
        p.textAlign = Paint.Align.CENTER
        c.drawText(ph, cx, cy - lr * 0.38f - (p.ascent() + p.descent()) / 2f, p)
        p.textAlign = Paint.Align.LEFT
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f) return
        val animating = tick()

        val pad = dp(10f).toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val r = min(w, h) / 2f - pad

        c.save()
        c.translate(0f, offsetY)
        if (abs(switchTilt) > 0.01f) c.rotate(switchTilt, cx, cy)
        if (switchScale < 0.999f) c.scale(switchScale, switchScale, cx, cy)

        // ---- 盘体：一张黑胶浮在纸上（单层投影 + 1px 外圈 + 细沟槽） ----
        p.reset()
        p.isAntiAlias = true
        p.style = Paint.Style.FILL
        // 整套界面只有唱盘有投影：y=8dp / blur=16dp / 18%
        p.color = 0x2E000000
        p.setShadowLayer(dp(16f).toFloat(), 0f, dp(8f).toFloat(), 0x2E000000)
        c.drawCircle(cx, cy, r, p)
        p.clearShadowLayer()

        if (!UiFlags.flat) {
            // 真机/截图：整块盘体与音槽来自缓存，每帧只 drawBitmap
            val disc = discBitmap(r)
            c.drawBitmap(disc, cx - disc.width / 2f, cy - disc.height / 2f, null)
        } else {
            // Robolectric flat 预览：保留纯色圆，避免 Shader/Bitmap 差异
            p.color = 0xFF141416.toInt()
            c.drawCircle(cx, cy, r, p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = dp(1f).toFloat()
            p.color = 0x8C000000.toInt()
            c.drawCircle(cx, cy, r, p)
            p.style = Paint.Style.FILL
        }

        c.save()
        c.rotate(angle, cx, cy)

        if (UiFlags.flat) {
            // 音槽：每 1.6dp 一道，0.5dp 白 3.5%
            p.style = Paint.Style.STROKE
            p.strokeWidth = dp(0.5f).toFloat()
            p.color = 0x09FFFFFF
            val gap = dp(1.6f)
            var rr = r - dp(4f)
            while (rr > r * 0.43f) {
                c.drawCircle(cx, cy, rr, p)
                rr -= gap
            }
            p.style = Paint.Style.FILL
        }

        // 标签：直径 = 盘径 0.41
        val lr = r * 0.41f
        if (UiFlags.flat) {
            p.color = 0xFFE4E5E7.toInt()
            c.drawCircle(cx, cy, lr, p)
            drawLabelPlaceholder(c, cx, cy, lr)
        } else if (shader != null && cover != null) {
            val b = cover!!
            val scale = (lr * 2f) / min(b.width, b.height).toFloat()
            mtx.reset()
            mtx.setScale(scale, scale)
            mtx.postTranslate(cx - b.width * scale / 2f, cy - b.height * scale / 2f)
            shader!!.setLocalMatrix(mtx)
            p.shader = shader
            p.alpha = (coverAlpha * 255f).toInt().coerceIn(0, 255)
            c.drawCircle(cx, cy, lr, p)
            p.alpha = 255
            p.shader = null
        } else {
            p.color = 0xFF26282B.toInt()
            c.drawCircle(cx, cy, lr, p)
            drawLabelPlaceholder(c, cx, cy, lr)
        }
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(1f).toFloat()
        p.color = 0x8C000000.toInt()
        c.drawCircle(cx, cy, lr, p)
        p.style = Paint.Style.FILL

        // 中心轴：7dp，浅金属
        p.color = 0xFFEFEFEF.toInt()
        c.drawCircle(cx, cy, dp(3.5f).toFloat(), p)
        c.restore()

        drawArm(c, cx, cy, r)
        c.restore()

        if (animating) postInvalidateOnAnimation()
    }

    /**
     * 唱臂：轴心座、配重锤、金属臂管、唱头、针尖，以及抬臂时的投影分离。
     *
     * 抬臂的三个视觉线索（真机俯视就是这样辨认的）：
     *  1. 臂头朝轴心回收、整体向光源反方向"缩"一点（透视）；
     *  2. 盘面上的针影变大变淡、与针尖脱开；
     *  3. 升降杆翘起。
     */
    private fun drawArm(c: Canvas, cx: Float, cy: Float, r: Float) {
        val g = armGeometry()
        val px = g[0]; val py = g[1]
        val hx0 = g[2]; val hy0 = g[3]
        val dx = g[4]; val dy = g[5]; val len = g[6]

        val lv = lift.coerceIn(-0.15f, 1.08f)
        val lf = lv.coerceAtLeast(0f)
        val liftPx = lf * dp(7f)

        // ① 盘面针影：落针时紧贴针尖，抬起后扩散变淡
        if (lv < 0.96f) {
            val a = (0x5A * (1f - lv).coerceIn(0f, 1f)).toInt()
            p.style = Paint.Style.FILL
            p.color = (a shl 24)
            p.setShadowLayer(dp(2f) + liftPx, 0f, dp(1f) + liftPx * 0.6f, (a shl 24))
            c.drawOval(hx0 - dp(2.6f), hy0 - dp(1.3f), hx0 + dp(2.6f), hy0 + dp(1.3f), p)
            p.clearShadowLayer()
        }

        // ② 臂头：抬起时整体朝光源反方向"抬起"（屏幕上向左上抬一点），
        //    水平落点基本不变——真机抬臂只是垂直离开盘面
        val hx = px + dx * len - lf * dp(2.0f)
        val hy = py + dy * len - lf * dp(6.0f)

        p.strokeCap = Paint.Cap.ROUND
        p.style = Paint.Style.STROKE
        // 金属臂管的暗边
        p.strokeWidth = dp(6.2f).toFloat()
        p.color = 0x66000000
        p.setShadowLayer(dp(2.5f) + liftPx, dp(0.5f) + lf * dp(4.5f), dp(1.6f) + lf * dp(3.5f),
            ((0x66 * (1f - 0.5f * lf)).toInt() shl 24))
        c.drawLine(px, py, hx, hy, p)
        p.clearShadowLayer()
        // 管身
        p.strokeWidth = dp(4.4f).toFloat()
        p.color = 0xFF8E949B.toInt()
        c.drawLine(px, py, hx, hy, p)
        // 高光（偏光源一侧）
        p.strokeWidth = dp(2.0f).toFloat()
        p.color = 0xFFDDE1E5.toInt()
        c.drawLine(px - dy * dp(0.5f), py + dx * dp(0.5f), hx - dy * dp(0.5f), hy + dx * dp(0.5f), p)
        p.strokeWidth = dp(0.7f).toFloat()
        p.color = 0x66FFFFFF
        c.drawLine(px - dy * dp(1.1f), py + dx * dp(1.1f), hx - dy * dp(1.1f), hy + dx * dp(1.1f), p)
        p.style = Paint.Style.FILL

        // ③ 配重锤（轴心后方）
        val bx = px - dx * dp(14f)
        val by = py - dy * dp(14f)
        p.setShadowLayer(dp(3f).toFloat(), 0f, dp(2f).toFloat(), 0x88000000.toInt())
        p.flatOr(0xFF6E747B.toInt()) {
            RadialGradient(bx - dp(2f), by - dp(2f), dp(8f).toFloat(),
                intArrayOf(0xFFD7DBDF.toInt(), 0xFF7B8188.toInt(), 0xFF3B3F44.toInt()),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        }
        c.drawCircle(bx, by, dp(6.5f).toFloat(), p)
        // 配重锤与臂管的连接杆
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(2.6f).toFloat()
        p.color = 0xFF9BA1A8.toInt()
        c.drawLine(bx, by, px, py, p)
        p.style = Paint.Style.FILL
        p.shader = null
        p.clearShadowLayer()

        // ④ 唱头：沿臂管方向的小方壳 + 针尖
        val ang = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
        c.save()
        c.rotate(ang, hx, hy)
        // 壳体的落地阴影：抬得越高越靠右下
        if (!UiFlags.flat) {
            p.setShadowLayer(dp(3f) + liftPx * 1.2f, dp(2f) + lf * dp(5f), dp(2f) + lf * dp(4f), 0x55000000)
        }
        rect.set(hx - dp(2.2f), hy - dp(4.6f), hx + dp(13f), hy + dp(4.6f))
        p.flatOr(0xFF2E3237.toInt()) {
            LinearGradient(rect.left, rect.top, rect.left, rect.bottom,
                intArrayOf(0xFF4A4F55.toInt(), 0xFF23262A.toInt()),
                floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
        }
        c.drawRoundRect(rect, dp(2.6f).toFloat(), dp(2.6f).toFloat(), p)
        p.shader = null
        p.clearShadowLayer()
        // 壳体高光
        p.color = 0x33FFFFFF
        rect.set(hx - dp(1.4f), hy - dp(4.0f), hx + dp(12f), hy - dp(2.2f))
        c.drawRoundRect(rect, dp(1.2f).toFloat(), dp(1.2f).toFloat(), p)
        p.color = 0xFFB7BDC4.toInt()
        c.drawCircle(hx + dp(2f), hy, dp(1.3f).toFloat(), p)
        c.restore()

        // 针尖：落在盘面时是一小段深色针杆，抬起后针杆"立"起来（长度按抬起量增加）
        p.style = Paint.Style.STROKE
        p.strokeCap = Paint.Cap.ROUND
        p.strokeWidth = dp(1.5f).toFloat()
        p.color = 0xFF14161A.toInt()
        val tipLen = dp(4f) + lf * dp(3f)
        c.drawLine(hx, hy, hx + dx * tipLen, hy + dy * tipLen, p)
        p.style = Paint.Style.FILL
        p.color = 0xFF050506.toInt()
        c.drawCircle(hx + dx * tipLen, hy + dy * tipLen, dp(1.2f).toFloat(), p)

        // ⑤ 轴心座（带一圈内凹与中心轴）
        p.setShadowLayer(dp(4f).toFloat(), 0f, dp(2f).toFloat(), 0x99000000.toInt())
        p.flatOr(0xFFC7CBD0.toInt()) {
            RadialGradient(px - dp(2f), py - dp(2f), dp(13f).toFloat(),
                intArrayOf(0xFFFFFFFF.toInt(), 0xFFC7CBD0.toInt(), 0xFF81868C.toInt()),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        }
        c.drawCircle(px, py, dp(9f).toFloat(), p)
        p.shader = null
        p.clearShadowLayer()
        // 轴承：一道细暗环 + 中心小孔，别做成"眼珠"
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(0.9f).toFloat()
        p.color = 0x44000000
        c.drawCircle(px, py, dp(6.2f).toFloat(), p)
        p.style = Paint.Style.FILL
        p.color = 0xFF3A3E43.toInt()
        c.drawCircle(px, py, dp(1.6f).toFloat(), p)

        // ⑥ 升降杆（抬臂杆）：真机在轴心右下角，抬起时翘起
        val leverX = px + dp(9f)
        val leverY = py + dp(4f)
        val leverDeg = -66f + 34f * lf
        val rad = Math.toRadians(leverDeg.toDouble())
        val lx = leverX + (cos(rad) * dp(7f)).toFloat()
        val ly = leverY + (sin(rad) * dp(7f)).toFloat()
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(2.2f).toFloat()
        p.strokeCap = Paint.Cap.ROUND
        p.color = 0xFF9BA1A8.toInt()
        c.drawLine(leverX, leverY, lx, ly, p)
        p.style = Paint.Style.FILL
        // 拨片：不是圆球，是个小圆角片，抬臂时翘起
        c.save()
        c.rotate(Math.toDegrees(rad.toDouble()).toFloat(), lx, ly)
        rect.set(lx - dp(1.6f), ly - dp(4.4f), lx + dp(3.4f), ly - dp(1.2f))
        p.color = 0xFFE7EAED.toInt()
        c.drawRoundRect(rect, dp(1.2f).toFloat(), dp(1.2f).toFloat(), p)
        p.color = 0x33000000
        c.drawRoundRect(rect, dp(1.2f).toFloat(), dp(1.2f).toFloat(), p.apply { style = Paint.Style.STROKE; strokeWidth = dp(0.6f).toFloat() })
        c.restore()
        p.style = Paint.Style.FILL
        p.color = 0x44000000
        c.drawCircle(leverX, leverY, dp(1.6f).toFloat(), p)
    }

    private companion object {
        /**
         * 唱片角速度（度/毫秒）。33⅓ 转约 200°/s，直接搬上来转得太凶，
         * 这里取 140°/s（约 2.6 秒一圈）——接近真机手感又不至于看晕。
         */
        const val SPIN_DEG_PER_MS = 0.14f

        /** 长按判定：按住 620ms 不动 = 进专辑页（和系统长按节奏一致） */
        const val LONG_PRESS_MS = 620L
    }

}

/* ============================ LCD 显示屏 ============================ */

/**
 * 古早 MP3 / 录音笔的绿色点阵屏：
 *   ┌ 深灰塑料边框（上亮下暗的倒角）
 *   └ 淡橄榄绿 STN 屏：扫描线 + 玻璃反光 + 点阵网格
 * 内容仿老机器：TRACK 03 / MP3 / 滚动歌名 / 分段电量条式进度 / 数码时间。
 */
class LcdView(context: Context) : View(context) {

    var title: String = ""
        set(v) { if (field != v) { field = v; scrollStart = 0L }; invalidate() }
    var artist: String = ""
        set(v) { if (field != v) { field = v; invalidate() } }
    var position: Long = 0L
        set(v) { if (field != v) { field = v; invalidate() } }
    var total: Long = 0L
        set(v) { if (field != v) { field = v; invalidate() } }
    var track: Int = 0
        set(v) { if (field != v) { field = v; invalidate() } }
    var playing: Boolean = false
        set(v) { if (field != v) { field = v; invalidate() } }
    /** 右上角的编码标签：MP3 / FLAC / AAC… */
    var codec: String = context.getString(R.string.w_lcd_codec_default)
        set(v) { if (field != v) { field = v; invalidate() } }
    /** 页眉右侧的小规格，如 "44.1/24"；空串时只显示 codec */
    var spec: String = ""
        set(v) { if (field != v) { field = v; invalidate() } }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val mono = Typeface.create("monospace", Typeface.BOLD)
    private val monoPlain = Typeface.create("monospace", Typeface.NORMAL)
    private val titleFace: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val frameRect = RectF()
    private val scrRect = RectF()
    private val tmpRect = RectF()
    private val clip = Path()
    private val iconPath = Path()
    private val barHeights = intArrayOf(3, 5, 4)

    private var frameShader: Shader? = null
    private var screenShader: Shader? = null
    private var screenInsetShader: Shader? = null
    private var glassShader: Shader? = null
    private var glassBottomShader: Shader? = null

    private var scrollStart = 0L
    private var attached = false

    private val ink = 0xFF2B3A1B.toInt()
    private val dim = 0x992B3A1B.toInt()

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        scrollStart = 0L
    }

    override fun onDetachedFromWindow() {
        attached = false
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val wf = w.toFloat()
        val hf = h.toFloat()
        val fr = dp(3f).toFloat()
        val inset = dp(4f).toFloat()
        val frameLeft = fr
        val frameTop = fr
        val frameRight = wf - fr
        val frameBottom = hf - fr
        val scrLeft = frameLeft + inset
        val scrTop = frameTop + inset
        val scrRight = frameRight - inset
        val scrBottom = frameBottom - inset
        frameShader = LinearGradient(0f, 0f, 0f, hf,
            intArrayOf(0xFF43474C.toInt(), 0xFF2E3135.toInt(), 0xFF1E2124.toInt()),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        screenShader = LinearGradient(0f, scrTop, 0f, scrBottom,
            intArrayOf(0xFFD5E2B3.toInt(), 0xFFC4D4A0.toInt(), 0xFFAEC087.toInt()),
            floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        screenInsetShader = LinearGradient(0f, scrTop, 0f, scrTop + dp(5f),
            0x55101308.toInt(), 0x00000000, Shader.TileMode.CLAMP)
        glassShader = LinearGradient(scrLeft, scrTop, scrRight * 0.75f, scrBottom,
            0x2AFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
        glassBottomShader = LinearGradient(0f, scrBottom - dp(2f), 0f, scrBottom,
            0x00FFFFFF, 0x26FFFFFF, Shader.TileMode.CLAMP)
    }

    override fun onDraw(c: Canvas) {
        if (Skin.aqua) {

                    val w = width.toFloat()
                    val h = height.toFloat()
                    if (w <= 0f || h <= 0f) return

                    /* ---------- 塑料边框 ---------- */
                    val fr = dp(3f).toFloat()
                    frameRect.set(fr, fr, w - fr, h - fr)
                    val frameRad = dp(Skin.LCD_RADIUS_DP).toFloat()
                    p.reset()
                    p.isAntiAlias = true
                    p.setShadowLayer(dp(4f).toFloat(), 0f, dp(2.5f).toFloat(), 0x55000000.toInt())
                    if (UiFlags.flat) {
                        p.shader = null
                        p.color = 0xFF313438.toInt()
                    } else {
                        p.shader = frameShader
                    }
                    c.drawRoundRect(frameRect, frameRad, frameRad, p)
                    p.shader = null
                    p.clearShadowLayer()
                    // 顶部倒角高光
                    p.color = 0x33FFFFFF
                    tmpRect.set(frameRect.left + 1f, frameRect.top + 1f, frameRect.right - 1f, frameRect.bottom - 1f)
                    c.drawRoundRect(tmpRect, frameRad - 1f, frameRad - 1f, p)
                    p.color = 0xFF313438.toInt()
                    tmpRect.set(frameRect.left + 1.6f, frameRect.top + 1.6f, frameRect.right - 1.6f, frameRect.bottom - 2.2f)
                    c.drawRoundRect(tmpRect, frameRad - 1.6f, frameRad - 1.6f, p)

                    /* ---------- 绿色点阵屏 ---------- */
                    val inset = dp(4f).toFloat()
                    scrRect.set(frameRect.left + inset, frameRect.top + inset, frameRect.right - inset, frameRect.bottom - inset)
                    val scrRad = dp(7f).toFloat()

                    if (UiFlags.flat) {
                        p.shader = null
                        p.color = 0xFFBFD09A.toInt()
                    } else {
                        p.shader = screenShader
                    }
                    c.drawRoundRect(scrRect, scrRad, scrRad, p)
                    p.shader = null

                    c.save()
                    clip.reset()
                    clip.addRoundRect(scrRect, scrRad, scrRad, Path.Direction.CW)
                    c.clipPath(clip)

                    // 内阴影（屏幕压进边框的感觉）
                    p.shader = screenInsetShader
                    c.drawRect(scrRect.left, scrRect.top, scrRect.right, scrRect.top + dp(5f), p)
                    p.shader = null

                    // 点阵扫描线
                    p.color = 0x071A2410
                    var y = scrRect.top + 1f
                    while (y < scrRect.bottom) {
                        c.drawRect(scrRect.left, y, scrRect.right, y + 1f, p)
                        y += dp(2.6f)
                    }
                    p.color = 0x051A2410
                    var x = scrRect.left + 1f
                    while (x < scrRect.right) {
                        c.drawRect(x, scrRect.top, x + 1f, scrRect.bottom, p)
                        x += dp(2.6f)
                    }

                    // 玻璃斜反光
                    p.shader = glassShader
                    c.drawRect(scrRect.left, scrRect.top, scrRect.right, scrRect.top + (scrRect.height() * 0.45f), p)
                    // 底边玻璃厚度：一条很淡的反光，屏幕不会像贴纸一样平
                    p.shader = glassBottomShader
                    c.drawRect(scrRect.left, scrRect.bottom - dp(2f), scrRect.right, scrRect.bottom, p)
                    p.shader = null

                    val padX = scrRect.left + dp(9f)
                    val right = scrRect.right - dp(9f)
                    val avail = right - padX

                    /* ---------- 页眉：TRACK / 电平 / MP3 ---------- */
                    p.reset()
                    p.isAntiAlias = true
                    p.typeface = monoPlain
                    p.textSize = dp(7.5f).toFloat()
                    p.color = dim
                    p.textAlign = Paint.Align.LEFT
                    val headBase = scrRect.top + dp(11.5f)
                    val trackTxt = if (track > 0) context.getString(R.string.w_lcd_track, track)
                    else context.getString(R.string.w_lcd_track_none)
                    c.drawText(trackTxt, padX, headBase, p)

                    // 右侧 MP3 标签 + 三格电平
                    p.textAlign = Paint.Align.RIGHT
                    val headRight = if (spec.isNotEmpty()) context.getString(R.string.w_lcd_spec_codec, spec, codec) else codec
                    c.drawText(headRight, right, headBase, p)
                    val labelW = p.measureText(headRight)
                    val barsRight = right - labelW - dp(7f)
                    p.color = if (playing) ink else 0x552B3A1B
                    for (i in 0 until 3) {
                        val bh = barHeights[i].toFloat()
                        val bw = dp(1.8f).toFloat()
                        val bx = barsRight - (3 - i) * dp(3.2f)
                        c.drawRect(bx, headBase - dp(bh) - dp(1f), bx + bw, headBase - dp(1f), p)
                    }

                    /* ---------- 歌名（带艺人，过长滚动） ---------- */
                    val label = if (artist.isNotEmpty() && title.isNotEmpty())
                        context.getString(R.string.w_lcd_now_playing, artist, title) else title
                    val titleSize = dp(13f).toFloat()
                    p.reset()
                    p.isAntiAlias = true
                    p.typeface = mono
                    p.textSize = titleSize
                    p.color = ink
                    p.textAlign = Paint.Align.LEFT
                    val baseTitle = scrRect.top + dp(31f)
                    val glyphW = dp(11f).toFloat()
                    val textX = padX + glyphW
                    val textAvail = right - textX
                    val tw = p.measureText(label)

                    // 播放/暂停指示：画的是「按下去会发生什么」——
                    // 正在播放显示两竖条（按下去=暂停），暂停时显示三角（按下去=播放）
                    if (playing) {
                        val bw = dp(2f)
                        c.drawRect(padX, baseTitle - dp(8f), padX + bw, baseTitle - dp(1f), p)
                        c.drawRect(padX + bw + dp(1.6f), baseTitle - dp(8f), padX + bw * 2 + dp(1.6f), baseTitle - dp(1f), p)
                    } else {
                        iconPath.reset()
                        iconPath.moveTo(padX, baseTitle - dp(8f))
                        iconPath.lineTo(padX + dp(6f), baseTitle - dp(4.5f))
                        iconPath.lineTo(padX, baseTitle - dp(1f))
                        iconPath.close()
                        c.drawPath(iconPath, p)
                    }

                    if (tw <= textAvail) {
                        // 轻微重影，像 STN 屏的拖影
                        p.color = 0x332B3A1B
                        c.drawText(label, textX + dp(0.8f), baseTitle, p)
                        p.color = ink
                        c.drawText(label, textX, baseTitle, p)
                    } else {
                        c.save()
                        c.clipRect(textX, scrRect.top + dp(16f), right, scrRect.top + dp(38f))
                        val gap = dp(28f).toFloat()
                        val cycle = tw + gap
                        val now = SystemClock.uptimeMillis()
                        if (scrollStart == 0L) scrollStart = now
                        val off = ((now - scrollStart) * 0.028f) % cycle
                        p.color = ink
                        var tx = textX - off
                        while (tx < right) {
                            c.drawText(label, tx, baseTitle, p)
                            tx += cycle
                        }
                        c.restore()
                        if (attached) postInvalidateOnAnimation()
                    }

                    /* ---------- 分段进度 + 数码时间 ---------- */
                    val progY = scrRect.top + dp(52f)
                    val blockH = dp(6f).toFloat()
                    val timeTxt = context.getString(
                        R.string.w_lcd_time,
                        fmt(position),
                        if (total > 0) fmt(total) else context.getString(R.string.w_lcd_time_unknown)
                    )
                    p.reset()
                    p.isAntiAlias = true
                    p.typeface = mono
                    p.textSize = dp(9f).toFloat()
                    p.color = ink
                    p.textAlign = Paint.Align.RIGHT
                    c.drawText(timeTxt, right, progY + blockH - dp(0.5f), p)
                    val timeW = p.measureText(timeTxt)

                    val barRight = right - timeW - dp(7f)
                    val blockW = dp(3f).toFloat()
                    val blockGap = dp(1.4f).toFloat()
                    val count = (((barRight - padX) / (blockW + blockGap)).toInt()).coerceIn(1, 64)
                    val ratio = if (total > 0) (position.toFloat() / total).coerceIn(0f, 1f) else 0f
                    val filled = (ratio * count).toInt()
                    var bx = padX
                    for (i in 0 until count) {
                        val on = i < filled
                        p.color = if (on) ink else 0x3A2B3A1B
                        c.drawRect(bx, progY, bx + blockW, progY + blockH, p)
                        bx += blockW + blockGap
                    }
                    // 播完的那一格用半格表示，像老机器的"走走停停"
                    if (filled < count && ratio > 0f) {
                        val frac = (ratio * count) - filled
                        p.color = ink
                        c.drawRect(padX + filled * (blockW + blockGap), progY,
                            padX + filled * (blockW + blockGap) + blockW * frac, progY + blockH, p)
                    }

                    c.restore()
    
        } else {

                    val w = width.toFloat()
                    val h = height.toFloat()
                    if (w <= 0f || h <= 0f) return

                    val right = w
                    val textRight = right - dp(70f)

                    // 标题：17sp / 500，中文正文字体，不再用等宽
                    tp.reset()
                    tp.isAntiAlias = true
                    tp.typeface = titleFace
                    tp.textSize = sp(17f)
                    tp.color = Skin.TEXT_PRIMARY
                    c.drawText(ellipsize(title.ifEmpty { context.getString(R.string.w_lcd_standby) }, tp, textRight), 0f, dp(21f).toFloat(), tp)

                    // 歌手：12.5sp / 52% 黑
                    tp.typeface = Typeface.DEFAULT
                    tp.textSize = sp(12.5f)
                    tp.color = Skin.TEXT_SECONDARY
                    c.drawText(ellipsize(artist.ifEmpty { context.getString(R.string.w_lcd_artist_empty) }, tp, textRight), 0f, dp(39f).toFloat(), tp)

                    // 时间码：10.5sp 等宽，读数才对齐
                    tp.typeface = monoPlain
                    tp.textSize = sp(10.5f)
                    tp.color = Skin.MONO_GREY
                    val time = context.getString(R.string.w_lcd_time_spaced, mmss(position), mmss(total))
                    c.drawText(time, right - tp.measureText(time), dp(21f).toFloat(), tp)

                    // 编码 / 音质：蓝色只在"可点的字"上，这里用次级灰
                    tp.textSize = sp(9.5f)
                    tp.color = Skin.TEXT_TERTIARY
                    val headRight = if (spec.isNotEmpty()) context.getString(R.string.w_lcd_spec_codec, spec, codec) else codec
                    c.drawText(headRight, right - tp.measureText(headRight), dp(39f).toFloat(), tp)

                    // 进度：2dp 轨道 + 红填充 + 9dp 圆点（12% 红光晕）
                    val py = h - dp(11f).toFloat()
                    p.reset()
                    p.isAntiAlias = true
                    p.style = Paint.Style.FILL
                    p.color = Skin.HAIRLINE
                    c.drawRoundRect(0f, py - dp(1f).toFloat(), right, py + dp(1f).toFloat(), dp(1f).toFloat(), dp(1f).toFloat(), p)
                    val frac = if (total > 0) (position.toFloat() / total).coerceIn(0f, 1f) else 0f
                    val x = right * frac
                    if (frac > 0f) {
                        p.color = Skin.RED
                        c.drawRoundRect(0f, py - dp(1f).toFloat(), x, py + dp(1f).toFloat(), dp(1f).toFloat(), dp(1f).toFloat(), p)
                        p.setShadowLayer(dp(6f).toFloat(), 0f, 0f, 0x1FE64040)
                        c.drawCircle(x, py, dp(4.5f).toFloat(), p)
                        p.clearShadowLayer()
                    }
    
        }
    }

    /** 3.4 LCD 的数码时间格式 */
    private fun fmt(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return String.format(java.util.Locale.US, "%02d:%02d", s / 60, s % 60)
    }

    private fun ellipsize(text: String, paint: TextPaint, max: Float): String {
        if (paint.measureText(text) <= max) return text
        return TextUtils.ellipsize(text, paint, max, TextUtils.TruncateAt.END).toString()
    }
}

class LyricsView(context: Context) : View(context) {

    var lines: List<Lrc.Line> = emptyList()
        set(v) {
            field = v
            rebuild()
            aligned = false
            center = 0f
            manualUntil = 0L
            lastFrame = 0L
            curIdx = -1
            invalidate()
        }

    var timeProvider: (() -> Long)? = null
    var emptyHint: String = context.getString(R.string.w_lyrics_empty)
    var emptySub: String = context.getString(R.string.w_lyrics_empty_sub)
    var onSeekLine: ((Long) -> Unit)? = null

    /** 页面计时器推动播放位置（毫秒），保证歌词实时换行 */
    fun progress(ms: Long) {
        if (ms == lastPos) return
        // 位置大幅跳变（拖唱盘 / 点歌词跳播 / seek）：立刻恢复自动跟随。
        // 否则之前手动上下翻歌词留下的 3 秒「手动浏览」窗口会把当前行钉在原地，
        // 表现就是「调了进度，歌词却没跟着走」。
        if (lastPos >= 0 && abs(ms - lastPos) > 1500) {
            manualUntil = 0L
            // 大跳变（拖唱盘 / seek）必须让歌词「瞬移」到新行，而不是平滑滚过去：
            // 指数平滑是按剩余距离的固定比例收敛的，跨半屏的 seek 会先慢后快地
            // 飘好几帧，看起来就像歌词在追赶进度。aligned=false 让下一帧直接吸附。
            aligned = false
        }
        lastPos = ms
        invalidate()
    }

    /** 外部开始拖动播放进度时调用：清掉「手动翻歌词」的窗口，让歌词立刻跟手 */
    fun resumeFollow() {
        manualUntil = 0L
        dragging = false
    }

    /** 当前平滑中心（测试用） */
    internal fun centerForTest() = center

    private class Row(val layout: StaticLayout, val height: Float, var top: Float)

    private val rows = ArrayList<Row>()
    private var totalH = 0f
    private var curIdx = -1
    private var curLayout: StaticLayout? = null
    /* 逐字高亮已移除：不再需要那一层「未唱」垫底 */
    /** 当前行切换的时刻：用于"旧字号淡出 / 新字号淡入"的短过渡 */
    private var hlStart = 0L
    private var lastPos = -1L

    private var center = 0f
    private var manualUntil = 0L
    private var lastFrame = 0L
    private var aligned = false
    private var dragging = false
    private var downY = 0f
    private var downAtMs = 0L
    private var movedPx = 0f
    private var attached = false
    private var lastMoveAt = 0L
    private var lastT = -1L

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val padX = dp(22f).toFloat()
    private val gap = dp(18f).toFloat()
    private val headerH = dp(4f).toFloat()
    private val bottomPad = dp(6f).toFloat()
    private var emptyShader: Shader? = null

    private val cNormal get() = Skin.TEXT_SECONDARY
    private val cActive get() = Skin.TEXT_PRIMARY
    private val cHeader get() = Skin.TEXT_TERTIARY
    /** 当前行底纹：跟随强调色；深色下用低透明白，避免蓝底在炭黑上发脏 */
    private val bandFill get() =
        if (Skin.dark) 0x1FFFFFFF else (Skin.accent and 0x00FFFFFF) or 0x20000000

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        lastFrame = 0L
        invalidate()
    }

    override fun onDetachedFromWindow() {
        attached = false
        super.onDetachedFromWindow()
    }

    /** 页面被隐藏（切到别的 tab / App 退到后台）时停掉自轮询，省电 */
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        attached = visibility == View.VISIBLE
        if (attached) {
            lastFrame = 0L
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuild()
        aligned = false
        if (w > 0 && h > 0) {
            val r = dp(23f).toFloat()
            val cxx = w / 2f
            val cyy = headerH + (h.toFloat() - bottomPad - headerH) / 2f - dp(22f)
            emptyShader = RadialGradient(cxx - r * 0.35f, cyy - r * 0.4f, r * 1.5f,
                intArrayOf(0xFF454A51.toInt(), 0xFF262A2F.toInt(), 0xFF14171A.toInt()),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        }
    }

    private fun textPaint(sizePx: Float, color: Int, bold: Boolean): TextPaint =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = sizePx
            this.color = color
            typeface = if (bold) Typeface.create(Typeface.DEFAULT_BOLD, Typeface.BOLD) else Typeface.DEFAULT
        }

    private fun build(text: String, sizePx: Float, color: Int, bold: Boolean, widthPx: Int): StaticLayout {
        val paint = textPaint(sizePx, color, bold)
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, widthPx)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(false)
            .setLineSpacing(dp(4f).toFloat(), 1f)
            .build()
    }

    private fun rebuild() {
        rows.clear()
        totalH = 0f
        curIdx = -1
        curLayout = null
        val avail = (width - padX * 2f).toInt()
        if (avail <= 0 || lines.isEmpty()) return
        var y = 0f
        for (l in lines) {
            val sl = build(l.text, sp(14f), cNormal, false, avail)
            val hh = sl.height.toFloat()
            rows.add(Row(sl, hh, y))
            y += hh + gap
        }
        totalH = y
    }

    private fun areaTop() = headerH
    private fun areaBottom() = height - bottomPad
    private fun areaCenter() = areaTop() + (areaBottom() - areaTop()) / 2f

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        if (lines.isEmpty() || rows.isEmpty()) {
            drawEmpty(c, w, h)
            return
        }

        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrame == 0L) 16L else (now - lastFrame).coerceIn(1, 80)
        lastFrame = now

        // timeProvider 为显式指定（预览/单测）；否则用页面计时器推来的位置
        val t = timeProvider?.invoke() ?: (if (lastPos >= 0L) lastPos else 0L)
        if (t != lastT) {
            lastT = t
            lastMoveAt = now
        }
        val idx = indexAt(t).coerceIn(0, rows.size - 1)

        val areaH = (areaBottom() - areaTop()).coerceAtLeast(1f)
        if (idx != curIdx) {
            // 首次确定当前行（进页面 / 重新载入歌词）不做过渡，直接是加粗态；
            // 只有行与行之间切换才播那 190ms，否则第一帧看着像"没高亮"
            val first = curIdx < 0
            curIdx = idx
            hlStart = if (first) 0L else now
            val avail = (width - padX * 2f).toInt()
            var size = sp(16.5f)
            var sl = build(lines[idx].text, size, cActive, true, avail)
            // 卡片很矮（小屏/横屏）时，超长句不要放大，否则一行就吃掉整屏
            if (sl.height > areaH * 0.8f) {
                size = sp(14.5f)
                sl = build(lines[idx].text, size, cActive, true, avail)
            }
            curLayout = sl
        }

        val row = rows[idx]
        val target = row.top + row.height / 2f
        if (!aligned) {
            center = target
            aligned = true
        } else if (now > manualUntil && !dragging) {
            // 指数平滑，行与行之间是滑过去的，不是跳过去
            center += (target - center) * (dt / 150f).coerceIn(0f, 1f)
        }

        val cy = areaCenter()
        val clipTop = areaTop()
        val clipBottom = areaBottom()

        // 不再整卡 saveLayer + DST_OUT 羽化：逐行按“离上下边缘的距离”乘 alpha，
        // 视觉等价，但省掉每帧一次离屏层和 GPU 带宽。fadeH 按卡片高度走比例，
        // 矮卡片收窄羽化，多露一两行。
        val fadeH = (areaH * 0.15f).coerceIn(dp(14f).toFloat(), dp(30f).toFloat())
        c.save()
        c.clipRect(0f, clipTop, w, clipBottom)

        // 当前行不加底色块（任何色块都会像"文本框"），只用左侧圆点 + 字重区分
        val dotY = cy - center + row.top + row.height / 2f
        p.reset()
        p.isAntiAlias = true
        p.color = Skin.AQUA
        p.setShadowLayer(dp(5f).toFloat(), 0f, 0f, 0x663B7DE0.toInt())
        c.drawCircle(dp(12f).toFloat(), dotY, dp(2.6f).toFloat(), p)
        p.clearShadowLayer()

        // 歌词行
        for (i in rows.indices) {
            val r = rows[i]
            val yTop = cy - center + r.top
            if (yTop + r.height < clipTop - dp(10f) || yTop > clipBottom + dp(10f)) continue
            val active = i == idx
            val sl = if (active) (curLayout ?: r.layout) else r.layout
            val hh = sl.height.toFloat()
            val drawY = yTop + (r.height - hh) / 2f
            val dist = abs(drawY + hh / 2f - cy) / ((clipBottom - clipTop) / 2f)
            // 上下边缘羽化：等价于原来 DST_OUT 擦除，但只改这一行的 paint.alpha
            val edgeK = minOf(
                ((drawY - clipTop) / fadeH).coerceIn(0f, 1f),
                ((clipBottom - (drawY + hh)) / fadeH).coerceIn(0f, 1f)
            )
            if (edgeK <= 0f) continue

            if (active) {
                // 换行时：普通字号的旧行淡出，放大加粗的新行淡入并从 0.975 浮到 1。
                // 之前是同一位置直接换 layout，视觉上就是"啪"地变粗。
                val growth = if (hlStart == 0L) 1f else ((now - hlStart) / 190f).coerceIn(0f, 1f)
                if (growth < 1f) {
                    r.layout.paint.alpha = ((1f - growth) * 190f * edgeK).toInt()
                    c.save()
                    c.translate(padX, yTop + (r.height - r.layout.height) / 2f)
                    r.layout.draw(c)
                    c.restore()
                    r.layout.paint.alpha = 255
                }
                // 统一按整行处理：放大加粗 + 淡入 + 从 0.975 浮到 1。
                // 原来这里走「逐字高亮」：垫一层灰字，再用裁切把已唱部分盖成亮色。
                // 中文逐字推进像打字机，裁切边界还会出现毛刺，观感并不好，已移除。
                sl.paint.alpha = (growth * 255f * edgeK).toInt()
                val sc = 0.975f + 0.025f * growth
                c.save()
                c.scale(sc, sc, w / 2f, drawY + hh / 2f)
                c.translate(padX, drawY)
                sl.draw(c)
                c.restore()
                sl.paint.alpha = 255
            } else {
                val alpha = (1f - dist * 0.9f).coerceIn(0.26f, 1f)
                sl.paint.alpha = (alpha * 255 * edgeK).toInt()
                c.save()
                c.translate(padX, drawY)
                sl.draw(c)
                c.restore()
            }
            sl.paint.clearShadowLayer()
        }

        c.restore()

        // 自己驱动下一帧：滚动中 60fps，静止时低频轮询，播放停住后进一步降频
        if (!attached) return
        val animating = hlStart > 0L && now - hlStart < 200L
        val moving = abs(target - center) > 0.6f || dragging || now < manualUntil || animating
        if (moving) {
            postInvalidateOnAnimation()
        } else {
            val idle = now - lastMoveAt > 1500L
            postInvalidateDelayed(if (idle) 700L else 120L)
        }
    }

    private fun drawEmpty(c: Canvas, w: Float, h: Float) {
        // 高度不够时只留一行提示，避免迷你黑胶被裁成半个
        if (h < dp(120f)) {
            p.reset()
            p.isAntiAlias = true
            p.textAlign = Paint.Align.CENTER
            p.typeface = Typeface.DEFAULT
            p.textSize = sp(12f)
            p.color = 0xFF9AA0A6.toInt()
            c.drawText(emptyHint, w / 2f, h / 2f + sp(4f), p)
            return
        }
        val cy = areaCenter()
        val r = dp(23f).toFloat()
        val cxx = w / 2f
        val cyy = cy - dp(22f)
        p.reset()
        p.isAntiAlias = true
        // 迷你黑胶：深色盘面 + 几圈细纹 + 浅色标签 + 中心孔
        p.setShadowLayer(dp(6f).toFloat(), 0f, dp(3f).toFloat(), 0x22000000.toInt())
        if (UiFlags.flat) {
            p.shader = null
            p.color = 0xFF2A2E33.toInt()
        } else {
            p.shader = emptyShader
        }
        c.drawCircle(cxx, cyy, r, p)
        p.shader = null
        p.clearShadowLayer()

        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(0.7f).toFloat()
        p.color = 0x22FFFFFF
        var rr = r * 0.86f
        while (rr > r * 0.5f) {
            c.drawCircle(cxx, cyy, rr, p)
            rr -= dp(2.6f)
        }
        p.style = Paint.Style.FILL
        p.color = 0xFFE9EAEC.toInt()
        c.drawCircle(cxx, cyy, r * 0.34f, p)
        p.color = 0xFFC4C7CC.toInt()
        c.drawCircle(cxx, cyy, dp(1.8f).toFloat(), p)

        p.textAlign = Paint.Align.CENTER
        p.typeface = Typeface.DEFAULT
        p.textSize = sp(13f)
        p.color = 0xFF8B9099.toInt()
        c.drawText(emptyHint, w / 2f, cy + dp(20f), p)
        if (emptySub.isNotEmpty()) {
            p.textSize = sp(11f)
            p.color = 0xFFAFB4BB.toInt()
            c.drawText(emptySub, w / 2f, cy + dp(38f), p)
        }
    }

    /** 当前高亮的行号（测试用） */
    internal fun currentLineIndex(): Int = curIdx

    private fun indexAt(t: Long): Int {
        var lo = 0
        var hi = lines.size - 1
        var ans = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].time <= t) { ans = mid; lo = mid + 1 } else hi = mid - 1
        }
        return ans
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (lines.isEmpty()) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = true
                downY = e.y
                downAtMs = SystemClock.uptimeMillis()
                movedPx = 0f
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging) {
                    val dy = e.y - downY
                    movedPx += abs(dy)
                    center = (center - dy).coerceIn(0f, totalH)
                    downY = e.y
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    dragging = false
                    val quick = SystemClock.uptimeMillis() - downAtMs < 300L && movedPx < dp(8f)
                    if (quick && e.actionMasked == MotionEvent.ACTION_UP) {
                        performClick()
                        val contentY = center + (e.y - areaCenter())
                        val idx = rows.indexOfLast { contentY >= it.top }.coerceAtLeast(0)
                        if (idx in lines.indices) onSeekLine?.invoke(lines[idx].time)
                        manualUntil = 0L
                    } else {
                        manualUntil = SystemClock.uptimeMillis() + 3000L
                    }
                    invalidate()
                }
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}

/* ============================ 顶部标题栏（Mac 菜单栏式） ============================ */

@SuppressLint("ViewConstructor") // 代码构造，无 XML 布局
class NavBarView(context: Context, private var inset: Int) : View(context) {

    /** 由 Activity 根据状态栏 / 刘海高度动态设置 */
    fun setInset(v: Int) {
        if (v != inset) { inset = v; rebuildShaders(); invalidate() }
    }

    var title: String = ""
        set(v) {
            if (field == v) return
            field = v
            // 标题是切页时唯一会变的文字：让它淡入并轻轻上浮 3dp，
            // 比"字突然换成另一个"要稳得多
            titleAnim?.cancel()
            // 从 0.45 起：正常看不出来，但任何一次被中断/丢弃的帧都不会留下"标题消失"
            titleAnim = android.animation.ValueAnimator.ofFloat(0.45f, 1f).apply {
                duration = Motion.FAST
                interpolator = Motion.STANDARD
                addUpdateListener { titleT = it.animatedValue as Float; invalidate() }
                start()
            }
            invalidate()
        }

    private var titleT = 1f
    private var titleAnim: android.animation.ValueAnimator? = null
    /** 右上角圆形金属图标键（0 = 不显示），不再出现文字胶囊 */
    var rightIcon: Int = 0
        set(v) {
            if (field != v) {
                field = v
                pressRight = false
                contentDescription = if (v == 0) null else Icons.label(v)
                invalidate()
            }
        }
    var onRight: (() -> Unit)? = null

    /**
     * 左上角返回键（0 = 不显示）。
     * 二级页面（设置 / 专辑 / 歌单详情）把返回放这里，页面内就不再自绘标题条，
     * 免得一个屏幕上出现两个标题、两个返回。
     */
    var leftIcon: Int = 0
        set(v) {
            if (field != v) {
                field = v
                pressLeft = false
                contentDescription = if (v == 0) null else Icons.label(v)
                invalidate()
            }
        }
    var onLeft: (() -> Unit)? = null

    private var pressRight = false
    private var pressLeft = false
    private var clickKey = 0
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rightRect = RectF()
    private val leftRect = RectF()
    private val bold = Typeface.create(Typeface.DEFAULT_BOLD, Typeface.BOLD)
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private var headerShader: Shader? = null
    private var rightKeyShader: Shader? = null
    private var leftKeyShader: Shader? = null

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildShaders()
    }

    private fun rebuildShaders() {
        if (width <= 0 || height <= 0) return
        val wf = width.toFloat()
        val hf = height.toFloat()
        headerShader = LinearGradient(0f, 0f, 0f, hf,
            intArrayOf(0xFFF7F7F8.toInt(), 0xFFE9EAEC.toInt(), 0xFFD6D7DA.toInt()),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        val barH = hf - inset
        val r = min(barH / 2f - dp(6f).toFloat(), dp(16f).toFloat())
        val cy = inset + barH / 2f
        val colors = intArrayOf(0xFFFFFFFF.toInt(), 0xFFE6E8EB.toInt(), 0xFFC9CCD1.toInt())
        val stops = floatArrayOf(0f, 0.55f, 1f)
        val rcx = wf - dp(12f) - r
        val lcx = dp(12f) + r
        rightKeyShader = RadialGradient(rcx - r * 0.3f, cy - r * 0.4f, r * 1.7f,
            colors, stops, Shader.TileMode.CLAMP)
        leftKeyShader = RadialGradient(lcx - r * 0.3f, cy - r * 0.4f, r * 1.7f,
            colors, stops, Shader.TileMode.CLAMP)
    }

    override fun onDraw(c: Canvas) {
        if (Skin.aqua) {

                    val w = width.toFloat()
                    val h = height.toFloat()
                    p.reset()
                    p.isAntiAlias = true
                    if (UiFlags.flat) {
                        p.shader = null
                        p.color = 0xFFE3E4E7.toInt()
                    } else {
                        p.shader = headerShader
                    }
                    c.drawRect(0f, 0f, w, h, p)
                    p.shader = null
                    p.color = 0xFFFFFFFF.toInt()
                    c.drawRect(0f, 0f, w, dp(1f).toFloat(), p)
                    p.color = 0xFF9EA1A6.toInt()
                    c.drawRect(0f, h - dp(1f).toFloat(), w, h, p)

                    if (title.isNotEmpty()) {
                        p.typeface = bold
                        p.textSize = dp(17f).toFloat()
                        p.textAlign = Paint.Align.CENTER
                        p.color = 0xFF3A3D42.toInt()
                        p.setShadowLayer(dp(0.8f).toFloat(), 0f, dp(0.8f).toFloat(), 0x88FFFFFF.toInt())
                        val base = inset + (h - inset) / 2f
                        val sc = c.save()
                        c.translate(0f, (1f - titleT) * dp(3f))
                        c.drawText(title, w / 2f, base - (p.ascent() + p.descent()) / 2f, p)
                        c.restoreToCount(sc)
                        p.clearShadowLayer()
                    }

                    drawKeys(c, w, h)

        } else {

                    val w = width.toFloat()
                    val h = height.toFloat()
                    p.reset()
                    p.isAntiAlias = true
                    // 纸白标题栏：纸纹来自宿主背景，这里只补一条发丝线；
                    // 深色主题需要自己铺不透明底
                    if (Skin.dark) {
                        p.color = Skin.PAPER
                        c.drawRect(0f, 0f, w, h, p)
                    }
                    p.color = Skin.HAIRLINE
                    c.drawRect(0f, h - dp(1f).toFloat(), w, h, p)

                    if (title.isNotEmpty()) {
                        p.typeface = medium
                        p.textSize = dp(17f).toFloat()
                        p.textAlign = Paint.Align.CENTER
                        p.color = Skin.TEXT_PRIMARY
                        val base = inset + (h - inset) / 2f
                        val sc = c.save()
                        c.translate(0f, (1f - titleT) * dp(3f))
                        c.drawText(title, w / 2f, base - (p.ascent() + p.descent()) / 2f, p)
                        c.restoreToCount(sc)
                    }

                    drawKeys(c, w, h)
    
        }
    }

    /**
     * 标题动画被窗口移除打断时，把透明度拉回终值。
     * 否则动画停在半透明，下次这个 View 再被复用时标题会一直发虚。
     */
    override fun onDetachedFromWindow() {
        titleAnim?.cancel()
        titleAnim = null
        titleT = 1f
        super.onDetachedFromWindow()
    }

    /** 左右两枚圆键的几何：都贴着标题条内边取 12dp 边距，直径随条高自适应 */
    private fun drawKeys(c: Canvas, w: Float, h: Float) {
        val barH = h - inset
        val r = min(barH / 2f - dp(6f).toFloat(), dp(16f).toFloat())
        val cy = inset + barH / 2f
        if (rightIcon != 0) {
            val cx = w - dp(12f) - r
            rightRect.set(cx - r, cy - r, cx + r, cy + r)
            drawKey(c, cx, cy, r, rightIcon, pressRight, rightKeyShader)
        }
        if (leftIcon != 0) {
            val cx = dp(12f) + r
            leftRect.set(cx - r, cy - r, cx + r, cy + r)
            drawKey(c, cx, cy, r, leftIcon, pressLeft, leftKeyShader)
        }
    }

    /**
     * 一枚圆键。灰蓝主题是凸起的金属圆片（按下变暗），纸白主题只在下按时
     * 铺一块 6% 黑——两套皮肤共用同一个键位，位置与直径完全一致。
     */
    private fun drawKey(c: Canvas, cx: Float, cy: Float, r: Float, icon: Int, down: Boolean, keyShader: Shader?) {
        p.reset()
        p.isAntiAlias = true
        if (Skin.aqua) {
            p.style = Paint.Style.FILL
            if (UiFlags.flat) {
                p.shader = null
                p.color = 0xFFE9EAEC.toInt()
            } else {
                p.shader = keyShader
            }
            if (down) p.color = shade(0xFFDCDEE2.toInt(), 0f)
            c.drawCircle(cx, cy, r, p)
            p.shader = null

            p.style = Paint.Style.STROKE
            p.strokeWidth = dp(1f).toFloat()
            p.color = if (down) 0xFF8F939A.toInt() else 0xFFAEB2B8.toInt()
            c.drawCircle(cx, cy, r, p)
            p.style = Paint.Style.FILL

            Icons.draw(c, p, icon, cx, cy, r * 0.92f, 0xFF3F434A.toInt())

            if (down) {
                p.color = 0x16000000.toInt()
                c.drawCircle(cx, cy, r, p)
            }
        } else {
            // 无底色图标键：按下只给一块 6% 黑（深色主题改为 8% 白）
            if (down) {
                p.color = if (Skin.dark) 0x14FFFFFF else 0x0F000000
                c.drawCircle(cx, cy, dp(18f).toFloat(), p)
            }
            Icons.draw(c, p, icon, cx, cy, dp(21f).toFloat(), Skin.INK)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (rightIcon == 0 && leftIcon == 0) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (rightIcon != 0 && rightRect.contains(e.x, e.y)) {
                    pressRight = true; invalidate(); return true
                }
                if (leftIcon != 0 && leftRect.contains(e.x, e.y)) {
                    pressLeft = true; invalidate(); return true
                }
                return false
            }
            MotionEvent.ACTION_UP -> {
                val hitRight = rightIcon != 0 && pressRight && rightRect.contains(e.x, e.y)
                val hitLeft = leftIcon != 0 && pressLeft && leftRect.contains(e.x, e.y)
                pressRight = false
                pressLeft = false
                invalidate()
                if (hitRight) {
                    clickKey = 1
                    performClick()
                    clickKey = 0
                }
                if (hitLeft) {
                    clickKey = -1
                    performClick()
                    clickKey = 0
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                pressRight = false
                pressLeft = false
                invalidate()
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        val key = clickKey
        clickKey = 0
        when (key) {
            1 -> {
                Motion.tick(this)
                onRight?.invoke()
            }
            -1 -> {
                Motion.tick(this)
                onLeft?.invoke()
            }
            else -> {
                if (rightIcon != 0) {
                    Motion.tick(this)
                    onRight?.invoke()
                } else if (leftIcon != 0) {
                    Motion.tick(this)
                    onLeft?.invoke()
                }
            }
        }
        return true
    }

}

/* ============================ 底部 Tab ============================ */

@SuppressLint("ViewConstructor") // 代码构造，无 XML 布局
class TabBarView(context: Context, private val onSelect: (Int) -> Unit) : LinearLayout(context) {

    var selected: Int = 0
        set(v) {
            val i = v.coerceIn(0, 3)
            if (field != i) {
                field = i
                refresh()
            }
        }
    private val buttons = ArrayList<TabButton>()

    init {
        orientation = HORIZONTAL
        setPadding(0, 0, 0, 0)
        background = Skin.shelf(context)
        // 纯图标：像硬件上刻出来的四个功能键，不再有文字标签
        val icons = intArrayOf(Icons.NOTE, Icons.SEARCH, Icons.COMMENT, Icons.USER)
        for (i in icons.indices) {
            val b = TabButton(context, icons[i])
            b.onClick = { select(i) }
            buttons.add(b)
            addView(b, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        }
        refresh()
    }

    fun select(i: Int) {
        // 不因“看起来已经选中”就吞掉点击：专辑页/设置页会把 Tab 高亮成 0/3，
        // 但当前页其实是 4/5，提前 return 会让这颗键完全失灵。
        selected = i
        refresh()
        onSelect(i)
    }

    private fun refresh() {
        if (buttons.isEmpty()) return
        buttons.forEachIndexed { index, b -> b.active = index == selected }
    }
}

@SuppressLint("ViewConstructor") // 代码构造，无 XML 布局
class TabButton(context: Context, private val kind: Int) : View(context) {

    init {
        contentDescription = Icons.label(kind)
    }

    var active: Boolean = false
        set(v) {
            if (field == v) return
            field = v
            invalidate()
            // 选中时图标轻轻弹一下：比"颜色突然变蓝"更像硬件按到位了
            if (v) Motion.pop(this)
        }
    var onClick: (() -> Unit)? = null
    private var press = false
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var activeShader: Shader? = null

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val pad = dp(3f).toFloat()
        val top = pad
        val bottom = h.toFloat() - pad
        activeShader = LinearGradient(0f, top, 0f, bottom,
            intArrayOf(0x24000000.toInt(), 0x12000000.toInt(), 0x28FFFFFF.toInt()),
            floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP)
    }

    override fun onDraw(c: Canvas) {
        if (Skin.aqua) {

                    val w = width.toFloat()
                    val h = height.toFloat()
                    if (w <= 0f) return
                    val pad = dp(3f).toFloat()
                    rect.set(pad, pad, w - pad, h - pad)
                    val rad = dp(9f).toFloat()
                    p.reset()
                    p.isAntiAlias = true
                    if (active || press) {
                        if (UiFlags.flat) {
                            p.shader = null
                            p.color = 0xFFD3D5D9.toInt()
                        } else {
                            p.shader = activeShader
                        }
                        c.drawRoundRect(rect, rad, rad, p)
                        p.shader = null
                        p.style = Paint.Style.STROKE
                        p.strokeWidth = dp(1f).toFloat()
                        p.color = 0x33565A62.toInt()
                        c.drawRoundRect(rect, rad, rad, p)
                        p.style = Paint.Style.FILL
                    }

                    // 图标：凹刻 + 选中时 Aqua 背光
                    val iconColor = if (active) Skin.AQUA else 0xFF6B7079.toInt()
                    val iconSize = dp(27f).toFloat()
                    val cy = (h - dp(6f)) / 2f
                    if (active) {
                        p.setShadowLayer(dp(7f).toFloat(), 0f, 0f, 0x553B7DE0.toInt())
                        Icons.draw(c, p, kind, w / 2f, cy, iconSize, iconColor)
                        p.clearShadowLayer()
                    } else {
                        // 凹刻：先画一层下移 1px 的白高光，再压深色图标
                        Icons.draw(c, p, kind, w / 2f, cy + dp(1f), iconSize, 0x99FFFFFF.toInt())
                        Icons.draw(c, p, kind, w / 2f, cy, iconSize, iconColor)
                    }

                    if (!active) {
                        // 未选中：图标下方一道浅浅的刻线，做出"刻在金属上"的感觉
                        p.reset()
                        p.isAntiAlias = true
                        p.color = 0x22FFFFFF
                        c.drawRect(w / 2f - dp(9f), h - dp(7f), w / 2f + dp(9f), h - dp(6.2f), p)
                    }
    
        } else {

                    val w = width.toFloat()
                    val h = height.toFloat()
                    if (w <= 0f) return

                    // 没有胶囊底、没有浮起：按下只给一块 6% 黑的方块反馈
                    if (press) {
                        p.reset()
                        p.isAntiAlias = true
                        p.color = if (Skin.dark) 0x14FFFFFF else 0x0F000000
                        c.drawRect(w / 2f - dp(18f), (h - dp(36f)) / 2f, w / 2f + dp(18f), (h + dp(36f)) / 2f, p)
                    }

                    val iconColor = if (active) Skin.RED else Skin.TEXT_SECONDARY
                    Icons.draw(c, p, kind, w / 2f, h / 2f, dp(21f).toFloat(), iconColor)
    
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { press = true; invalidate(); return true }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val up = e.actionMasked == MotionEvent.ACTION_UP
                press = false
                invalidate()
                if (up) performClick()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        if (!isEnabled) return false
        super.performClick()
        Motion.tick(this)
        onClick?.invoke()
        return true
    }

}

/* ============================ 下载按钮 ============================ */

/**
 * 列表行右侧的下载键。
 *
 * 三态：未下载（下载箭头）/ 下载中（环形进度）/ 已下载（对勾）。
 * 下载中每 300ms 自取一次进度——只有在"看得见且确实在下载"时才跑计时器，
 * 列表滚动时不会每个行都挂一个高频任务。
 */
class DownloadButton(context: Context) : View(context) {

    private var song: Song? = null
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val checkPath = Path()
    private val arcRect = RectF()
    private val ui = Handler(Looper.getMainLooper())

    /** 绘制热路径不能每帧扫全量下载索引；状态在 bind/300ms tick 时刷新 */
    private var downloadedCache = false
    private var queuedCache = false

    private fun refreshState() {
        val s = song ?: return
        downloadedCache = Download.isDownloaded(s)
        queuedCache = Download.isQueued(s.id)
    }

    private val tick = object : Runnable {
        override fun run() {
            refreshState()
            invalidate()
            val id = song?.id ?: return
            if (queuedCache) ui.postDelayed(this, 300L)
        }
    }

    init {
        isClickable = true
        contentDescription = context.getString(R.string.w_download)
        setOnClickListener {
            val s = song ?: return@setOnClickListener
            Motion.tick(this)
            when {
                Download.isDownloaded(s) -> com.skeuo.music.util.toast(
                    context.getString(R.string.w_download_done, s.name)
                )
                Download.isQueued(s.id) -> com.skeuo.music.util.toast(
                    context.getString(R.string.w_download_in_progress)
                )
                Download.needsPermission() -> onNeedPermission?.invoke(s)
                else -> {
                    // 入队失败时 enqueue 自己会说明原因（未登录等），这里不要再盖一条
                    val n = Download.enqueue(listOf(s))
                    if (n > 0) com.skeuo.music.util.toast(
                        context.getString(R.string.w_download_started, s.name)
                    )
                    invalidate()
                    ui.removeCallbacks(tick)
                    ui.postDelayed(tick, 120L)
                }
            }
        }
    }

    /** 需要存储权限时由页面接管申请（Android 8/9 才会走到） */
    var onNeedPermission: ((Song) -> Unit)? = null

    fun bind(s: Song) {
        if (song?.id != s.id) {
            song = s
            ui.removeCallbacks(tick)
            refreshState()
            if (queuedCache) ui.postDelayed(tick, 120L)
        } else {
            refreshState()
        }
        invalidate()
    }

    override fun onDetachedFromWindow() {
        ui.removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refreshState()
        if (queuedCache) {
            ui.removeCallbacks(tick)
            ui.postDelayed(tick, 200L)
        }
    }

    override fun onDraw(c: Canvas) {
        val s = song ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        p.reset()
        p.isAntiAlias = true

        when {
            downloadedCache -> {
                // 已下载：一枚安静的勾，选中时跟着强调色
                p.style = Paint.Style.STROKE
                p.strokeWidth = dp(1.6f).toFloat()
                p.strokeCap = Paint.Cap.ROUND
                p.strokeJoin = Paint.Join.ROUND
                p.color = if (Skin.aqua) Skin.AQUA_DARK else 0xFF5C9E6E.toInt()
                val r = dp(4.6f).toFloat()
                checkPath.reset()
                checkPath.moveTo(cx - r, cy + r * 0.05f)
                checkPath.lineTo(cx - r * 0.28f, cy + r * 0.78f)
                checkPath.lineTo(cx + r, cy - r * 0.72f)
                c.drawPath(checkPath, p)
                p.style = Paint.Style.FILL
            }
            queuedCache -> {
                // 下载中：底环 + 进度弧；进度未知（刚入队）时画一段匀速转的小弧
                val r = dp(6.4f).toFloat()
                p.style = Paint.Style.STROKE
                p.strokeWidth = dp(1.7f).toFloat()
                p.color = if (Skin.aqua) 0x333B7DE0 else 0x22141414
                c.drawCircle(cx, cy, r, p)
                p.color = if (Skin.aqua) Skin.AQUA_DARK else Skin.RED
                val pct = Download.progressOf(s.id)
                val sweep = if (pct > 0) 360f * pct / 100f else 70f
                val start = if (pct > 0) -90f
                else (SystemClock.uptimeMillis() % 1000L) * 0.36f - 90f
                arcRect.set(cx - r, cy - r, cx + r, cy + r)
                c.drawArc(arcRect, start, sweep, false, p)
                p.style = Paint.Style.FILL
            }
            else -> {
                // 未下载：向下的箭头 + 底部托盘，和其余图标同一线宽
                p.style = Paint.Style.STROKE
                p.strokeWidth = dp(1.5f).toFloat()
                p.strokeCap = Paint.Cap.ROUND
                p.color = 0xFF7C8189.toInt()
                val top = cy - dp(5.2f)
                val bot = cy + dp(2.2f)
                c.drawLine(cx, top, cx, bot, p)
                c.drawLine(cx - dp(3.4f), bot - dp(3.2f), cx, bot, p)
                c.drawLine(cx + dp(3.4f), bot - dp(3.2f), cx, bot, p)
                p.strokeWidth = dp(1.7f).toFloat()
                val ty = cy + dp(6.6f)
                c.drawLine(cx - dp(4.4f), ty, cx + dp(4.4f), ty, p)
                p.style = Paint.Style.FILL
            }
        }
    }
}

/* ============================ 骨架屏 ============================ */

/**
 * 列表骨架：数据没到之前先铺几行"占位行"，让首屏不是一块空白。
 *
 * 行高、左侧方块尺寸和 [SongRow] 对齐，数据到达后切换过去不会跳高度。
 * 呼吸用时间函数自驱动（只在可见时跑），比扫光渐变省一层离屏绘制。
 */
class SkeletonView(context: Context) : View(context) {

    var rows: Int = 6
        set(v) { field = v.coerceIn(1, 12); invalidate() }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tmpRect = RectF()
    private val rowH = dp(58f).toFloat()
    private val padX = dp(10f).toFloat()
    private val padY = dp(8f).toFloat()

    init { visibility = GONE }

    fun show() {
        if (visibility != VISIBLE) {
            visibility = VISIBLE
            val d = Motion.duration(Motion.FAST)
            if (d == 0L) {
                alpha = 1f
            } else {
                alpha = 0f
                animate().alpha(1f).setDuration(d).start()
            }
        }
        invalidate()
    }

    fun hide() {
        if (visibility != VISIBLE) return
        animate().cancel()
        val d = Motion.duration(Motion.FAST)
        if (d == 0L) {
            alpha = 0f
            visibility = GONE
            return
        }
        animate().alpha(0f).setDuration(d).withEndAction {
            if (alpha == 0f) visibility = GONE
        }.start()
    }

    // 这个骨架层没有背景、也没有子 View，绘制流程完全由自己接管：
    // 走 super.draw() 只会多跑一遍空 onDraw / dispatchDraw。
    // lint 的 MissingSuperCall 是 ERROR 级，不豁免的话 assembleRelease 直接失败。
    @SuppressLint("MissingSuperCall")
    override fun draw(c: Canvas) {
        if (visibility != VISIBLE) return
        val w = width.toFloat()
        if (w <= 0f) return
        // 0.9~1.0 的缓慢呼吸，别做成"闪"
        val phase = (SystemClock.uptimeMillis() % 1800L) / 1800f
        val k = 0.82f + 0.18f * (1f - kotlin.math.abs(phase - 0.5f) * 2f)
        val base = when {
            Skin.dark -> 0xFF2A303A.toInt()
            Skin.aqua -> 0xFFDDE0E4.toInt()
            else -> 0xFFE8E8E9.toInt()
        }
        p.color = base
        p.alpha = (255 * k).toInt()

        val cover = dp(40f).toFloat()
        val coverR = dp(6f).toFloat()
        val barR = dp(4f).toFloat()
        var y = padY
        var i = 0
        while (i < rows && y < height) {
            // 封面占位
            tmpRect.set(padX, y + dp(9f), padX + cover, y + dp(9f) + cover)
            c.drawRoundRect(tmpRect, coverR, coverR, p)
            // 主标题 / 副标题两条：长度按行错开，不然六行一样长会很"假"
            val tx = padX + cover + dp(10f)
            val maxW = w - tx - padX
            val top = y + dp(16f)
            val k1 = when (i % 3) { 0 -> 0.58f; 1 -> 0.44f; else -> 0.66f }
            val k2 = when (i % 3) { 0 -> 0.30f; 1 -> 0.24f; else -> 0.36f }
            tmpRect.set(tx, top, tx + maxW * k1, top + dp(10f))
            c.drawRoundRect(tmpRect, barR, barR, p)
            tmpRect.set(tx, top + dp(17f), tx + maxW * k2, top + dp(25f))
            c.drawRoundRect(tmpRect, barR, barR, p)
            y += rowH
            i++
        }
        p.alpha = 255
        postInvalidateOnAnimation()
    }
}

/* ============================ 状态提示 ============================ */

/**
 * 列表状态提示：一行灰字。
 *
 * "正在…"这类文案会在文字上方补三个呼吸的小点——之前是纯静态文字，等待时
 * 看起来像卡住了。小点用 [postInvalidateOnAnimation] 自驱动，只在可见且
 * 确实在加载时跑，不影响空闲时的功耗。
 */
class HintView(context: Context) : TextView(context) {

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        textSize = Design.Type.BODY_S
        setTextColor(Skin.TEXT_SECONDARY)
        gravity = Gravity.CENTER
        // 上方留出三个点的位置，文字才不会和点叠在一起
        setPadding(dp(4f), dp(16f), dp(4f), dp(6f))
    }

    private val busyPrefix: String get() = context.getString(R.string.w_hint_busy_prefix)

    private val busy: Boolean get() = visibility == VISIBLE && text.startsWith(busyPrefix)

    /** 空态 / 错误态的示意图标：按文案自动选，调用方不用逐处设置 */
    private var glyph = 0

    override fun setText(text: CharSequence?, type: BufferType?) {
        super.setText(text, type)
        val t = text?.toString().orEmpty()
        val g = if (t.startsWith(busyPrefix)) 0 else glyphFor(t)
        if (g != glyph) {
            glyph = g
            // 有图标时上方多留 18dp 给图形，没有图标时收紧，避免文案悬在半空
            setPadding(paddingLeft, dp(if (g != 0) 34f else 16f), paddingRight, paddingBottom)
        }
        invalidate()
    }

    private fun glyphFor(t: String): Int = when {
        t.isEmpty() -> 0
        t.contains(context.getString(R.string.w_hint_kw_more)) -> 0
        t.contains(context.getString(R.string.w_hint_kw_found)) ||
            t.contains(context.getString(R.string.w_hint_kw_search)) -> Icons.SEARCH
        t.contains(context.getString(R.string.w_hint_kw_comment)) -> Icons.COMMENT
        t.contains(context.getString(R.string.w_hint_kw_album)) -> Icons.ALBUM
        t.contains(context.getString(R.string.w_hint_kw_playlist)) ||
            t.contains(context.getString(R.string.w_hint_kw_play_song)) -> Icons.NOTE
        t.contains(context.getString(R.string.w_hint_kw_fail)) ||
            t.contains(context.getString(R.string.w_hint_kw_error)) -> Icons.REFRESH
        else -> 0
    }

    override fun draw(c: Canvas) {
        if (glyph != 0 && !busy && text.isNotEmpty()) {
            p.reset()
            p.isAntiAlias = true
            Icons.draw(
                c, p, glyph, width / 2f, paddingTop * 0.40f,
                dp(19f).toFloat(), Skin.TEXT_TERTIARY
            )
        }
        if (busy) {
            val gap = dp(9f).toFloat()
            val r = dp(2.1f).toFloat()
            val cy = paddingTop * 0.42f
            val cx = width / 2f - gap
            p.reset()
            p.isAntiAlias = true
            p.color = Skin.TEXT_SECONDARY
            val phase = (SystemClock.uptimeMillis() % 1000L) / 1000f
            for (i in 0 until 3) {
                val d = (phase - i * 0.12f + 1f) % 1f
                val k = 0.35f + 0.65f * (1f - kotlin.math.abs(d - 0.5f) * 2f).coerceIn(0f, 1f)
                p.alpha = (k * 255).toInt()
                c.drawCircle(cx + i * gap, cy, r, p)
            }
            p.alpha = 255
            postInvalidateOnAnimation()
        }
        super.draw(c)
    }
}

/* ============================ 拟物滑块 ============================ */

/**
 * 嵌进铝板的金属滑块（UAC 独占的软件音量用）。
 *
 * 不用系统 SeekBar：这个 App 全部自绘，SeekBar 的 Material 样式在这套拟物界面里很突兀，
 * 而且它的步进和最小值/最大值行为不好精确控制。
 *
 * 行为要点：
 *  · 拖动按 [stepDrag] 量化（默认 5‰），避免手指抖动产生锯齿状跳变；
 *  · 微调按钮走 [value] 直接赋值，可以是 1‰ 的精度；
 *  · 在 ScrollView 里必须 [requestDisallowInterceptTouchEvent]，否则横向拖动会被判成滚动。
 */
class SkeuSlider(context: Context) : View(context) {

    var max: Int = 1000
        set(v) { field = if (v < 1) 1 else v; invalidate() }

    var value: Int = 1000
        set(v) {
            val n = v.coerceIn(0, max)
            if (field != n) {
                field = n
                invalidate()
            }
        }

    // 用 View 自带的 isEnabled：自己再声明一个 enabled 会和 setEnabled(Z)V 撞 JVM 签名

    /** 拖动量化步长（档位单位）。设 1 就是完全连续 */
    var stepDrag: Int = 5

    var onValue: ((Int) -> Unit)? = null

    private var press = false
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val groove = RectF()
    private val fill = RectF()
    private val knob = RectF()
    private val clipPath = Path()
    private var grooveShader: Shader? = null
    private var fillShader: Shader? = null
    private var knobShader: Shader? = null
    private var glossShader: Shader? = null

    init {
        isClickable = true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildShaders()
    }

    override fun setEnabled(enabled: Boolean) {
        if (isEnabled == enabled) return
        super.setEnabled(enabled)
        rebuildShaders()
        invalidate()
    }

    private fun rebuildShaders() {
        val h = height.toFloat()
        if (h <= 0f) return
        val cy = h / 2f
        val trackH = dp(6f).toFloat()
        val trackTop = cy - trackH / 2f
        val trackBottom = trackTop + trackH
        val kh = dp(18f).toFloat()
        val kTop = cy - kh / 2f
        val kBottom = kTop + kh
        val on = isEnabled
        val accent = if (on) Skin.accent else 0xFF9EA2A8.toInt()
        val accentDeep = if (on) shade(Skin.accent, 0.18f) else 0xFF7C828B.toInt()
        grooveShader = LinearGradient(0f, trackTop, 0f, trackBottom,
            intArrayOf(0xFF8F949B.toInt(), 0xFFDCDFE3.toInt()), null, Shader.TileMode.CLAMP)
        fillShader = LinearGradient(0f, trackTop, 0f, trackBottom,
            intArrayOf(accent, accentDeep), null, Shader.TileMode.CLAMP)
        knobShader = LinearGradient(0f, kTop, 0f, kBottom,
            intArrayOf(
                if (on) 0xFFFFFFFF.toInt() else 0xFFF0F1F3.toInt(),
                if (on) 0xFFD3D7DC.toInt() else 0xFFC9CCCF.toInt()
            ), null, Shader.TileMode.CLAMP)
        glossShader = LinearGradient(0f, kTop, 0f, kTop + kh * 0.5f,
            0x66FFFFFF.toInt(), 0x00FFFFFF.toInt(), Shader.TileMode.CLAMP)
    }

    private fun knobW(): Float = dp(20f).toFloat()

    /** 手指 x → 档位（两端各留出半个滑块，保证滑块不会画出边界） */
    private fun valueAt(x: Float): Int {
        val w = width.toFloat()
        val kw = knobW()
        val usable = w - kw
        if (usable <= 0f) return 0
        val t = ((x - kw / 2f) / usable).coerceIn(0f, 1f)
        val raw = (t * max)
        val st = if (stepDrag < 1) 1 else stepDrag
        return ((raw / st).roundToInt() * st).coerceIn(0, max)
    }

    private fun knobCx(): Float {
        val w = width.toFloat()
        val kw = knobW()
        val usable = w - kw
        return if (usable <= 0f) kw / 2f else kw / 2f + usable * (value.toFloat() / max.toFloat())
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val kw = knobW()
        val cx = knobCx()
        val cy = h / 2f
        val trackH = dp(6f).toFloat()
        val trackTop = cy - trackH / 2f
        val left = kw / 2f
        val right = w - kw / 2f

        p.reset()
        p.isAntiAlias = true

        val on = isEnabled

        // ① 凹槽：上暗下亮 = 凹进去（和 SkeuButton 的外凸相反）
        groove.set(left, trackTop, right, trackTop + trackH)
        p.setShadowLayer(dp(1f).toFloat(), 0f, dp(0.8f).toFloat(), 0x33000000.toInt())
        p.shader = grooveShader
        c.drawRoundRect(groove, trackH / 2f, trackH / 2f, p)
        p.shader = null
        p.clearShadowLayer()

        // ② 已走过的部分：强调色渐变
        if (cx > left) {
            fill.set(left, trackTop, cx.coerceAtMost(right), trackTop + trackH)
            p.shader = fillShader
            c.drawRoundRect(fill, trackH / 2f, trackH / 2f, p)
            p.shader = null
        }

        // ③ 凹槽描边
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(0.8f).toFloat()
        p.color = if (on) 0x55000000.toInt() else 0x33000000.toInt()
        c.drawRoundRect(groove, trackH / 2f, trackH / 2f, p)
        p.style = Paint.Style.FILL

        // ④ 金属滑块
        val kh = dp(18f).toFloat()
        val kTop = cy - kh / 2f
        knob.set(cx - kw / 2f, kTop, cx + kw / 2f, kTop + kh)
        val rad = dp(4f).toFloat()
        p.setShadowLayer(dp(2.5f).toFloat(), 0f, dp(1.2f).toFloat(), 0x55000000.toInt())
        p.shader = knobShader
        c.drawRoundRect(knob, rad, rad, p)
        p.shader = null
        p.clearShadowLayer()

        if (press && on) {
            p.color = 0x14000000.toInt()
            c.drawRoundRect(knob, rad, rad, p)
        }

        // 顶部高光
        c.save()
        clipPath.reset()
        clipPath.addRoundRect(knob, rad, rad, Path.Direction.CW)
        c.clipPath(clipPath)
        p.shader = glossShader
        c.drawRect(knob.left, knob.top, knob.right, knob.top + kh * 0.5f, p)
        p.shader = null
        c.restore()

        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(1f).toFloat()
        p.color = if (on) 0xFF8C9198.toInt() else 0xFFB0B4B9.toInt()
        c.drawRoundRect(knob, rad, rad, p)
        p.style = Paint.Style.FILL

        // 中缝：一条竖线，像真旋钮的防滑纹
        p.color = if (on) 0x55000000.toInt() else 0x33000000.toInt()
        p.strokeWidth = dp(1f).toFloat()
        c.drawLine(cx, kTop + kh * 0.28f, cx, kTop + kh * 0.72f, p)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 别让 ScrollView 把横向拖动抢走
                parent?.requestDisallowInterceptTouchEvent(true)
                press = true
                value = valueAt(e.x)
                onValue?.invoke(value)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val n = valueAt(e.x)
                if (n != value) {
                    value = n
                    onValue?.invoke(value)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (press) {
                    press = false
                    invalidate()
                    Motion.press(this, false)
                }
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        Motion.tick(this)
        return true
    }

    /** 微调：外部按钮调用，走精确值（不受拖动量化影响） */
    fun nudge(delta: Int) {
        if (!isEnabled) return
        value = (value + delta).coerceIn(0, max)
        onValue?.invoke(value)
        Motion.tick(this)
    }
}

/* ============================ 颜色小工具 ============================ */

fun shade(color: Int, amount: Float): Int {
    if (amount >= 0f) {
        val k = 1f - amount
        return argbI(255, ((color shr 16) and 0xFF) * k, ((color shr 8) and 0xFF) * k, (color and 0xFF) * k)
    }
    val k = -amount
    return argbI(255,
        ((color shr 16) and 0xFF) + (255 - ((color shr 16) and 0xFF)) * k,
        ((color shr 8) and 0xFF) + (255 - ((color shr 8) and 0xFF)) * k,
        (color and 0xFF) + (255 - (color and 0xFF)) * k)
}

private fun argbI(a: Int, r: Float, g: Float, b: Float): Int {
    fun f(v: Float) = (if (v < 0f) 0 else if (v > 255f) 255 else v.toInt())
    return (a shl 24) or (f(r) shl 16) or (f(g) shl 8) or f(b)
}
