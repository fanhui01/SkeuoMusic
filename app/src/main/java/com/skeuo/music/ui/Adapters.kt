package com.skeuo.music.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.skeuo.music.R
import com.skeuo.music.api.Comment
import com.skeuo.music.api.Playlist
import com.skeuo.music.api.Song
import com.skeuo.music.util.Images
import com.skeuo.music.util.dp
import com.skeuo.music.util.humanTime
import com.skeuo.music.util.mmss
import com.skeuo.music.util.pic
import com.skeuo.music.util.sp

/** 列表统一外观：皮革底 + 米色字 + 橙色当前项标记 */
fun styleList(ctx: Context, lv: ListView) {
    // 系统默认把 selector 画在 item 之下，而被白色行背景整个盖住 —— 手指按下去
    // 什么反馈都没有。提到上层，并收成带圆角的浅色块，才有"整行被按下去"的感觉。
    lv.selector = RowSelector(ctx)
    lv.setDrawSelectorOnTop(true)
    lv.divider = HairlineDivider(ctx)
    lv.dividerHeight = ctx.dp(1f)
    lv.isVerticalScrollBarEnabled = false
    lv.setBackgroundColor(Color.TRANSPARENT)
    // 拟物界面边缘不该出现系统那圈蓝/灰拉伸光晕，到头反馈交给内容自己
    lv.overScrollMode = View.OVER_SCROLL_NEVER

    // 内容滚到卡片边缘时柔和淡出：贴在卡片内边，只在"这一侧还有没看完的内容"时出现
    lv.post { attachEdgeFade(ctx, lv) }

    // 首屏数据到达时整体淡入 + 上浮 6dp：原本是"啪"地出现一整屏
    lv.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
        private var revealed = false
        override fun onLayoutChange(
            v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or_: Int, ob: Int
        ) {
            if (revealed || lv.childCount == 0) return
            revealed = true
            lv.alpha = 0f
            lv.translationY = ctx.dp(6f).toFloat()
            lv.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(Motion.BASE)
                .setInterpolator(Motion.STANDARD)
                .start()
        }
    })
}

private const val EDGE_FADE_TAG = "skeuo-edge-fade"

/**
 * 给列表挂上下两条边缘渐隐。
 *
 * 用 OnPreDraw 观测首末可见项，而不是占用 OnScrollListener —— 评论页和搜索页
 * 各自在用那个回调做触底加载，抢过来会把分页弄坏。
 */
private fun attachEdgeFade(ctx: Context, lv: ListView) {
    val parent = lv.parent as? android.widget.FrameLayout ?: return
    if (parent.findViewWithTag<View>(EDGE_FADE_TAG) != null) return
    val h = ctx.dp(14f)
    val top = EdgeFade(ctx, true).apply { tag = EDGE_FADE_TAG; alpha = 0f }
    val bottom = EdgeFade(ctx, false).apply { tag = EDGE_FADE_TAG; alpha = 0f }
    parent.addView(top, android.widget.FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, h
    ).apply { gravity = Gravity.TOP })
    parent.addView(bottom, android.widget.FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, h
    ).apply { gravity = Gravity.BOTTOM })

    lv.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
        override fun onPreDraw(): Boolean {
            if (!lv.isAttachedToWindow) return true
            val count = lv.adapter?.count ?: 0
            val firstChild = lv.getChildAt(0)
            val lastChild = lv.getChildAt(lv.childCount - 1)
            val atTop = count == 0 || (lv.firstVisiblePosition <= 0 &&
                (firstChild == null || firstChild.top >= lv.paddingTop - 1))
            val atBottom = count == 0 || (lv.lastVisiblePosition >= count - 1 &&
                (lastChild == null || lastChild.bottom <= lv.height - lv.paddingBottom + 1))
            fade(top, !atTop)
            fade(bottom, !atBottom)
            return true
        }
    })
}

private fun fade(v: View, show: Boolean) {
    val target = if (show) 1f else 0f
    if (kotlin.math.abs(v.alpha - target) < 0.02f) return
    v.animate().alpha(target).setDuration(Motion.FAST).start()
}

/** 一条单向渐变，颜色取极淡的黑：纸白与灰蓝两张卡片都压得住 */
@SuppressLint("ViewConstructor") // 代码构造，无 XML 布局
private class EdgeFade(ctx: Context, private val fromTop: Boolean) : View(ctx) {

    private val p = android.graphics.Paint()
    private var built = -1f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        built = -1f
    }

    override fun onDraw(c: android.graphics.Canvas) {
        val h = height.toFloat()
        if (h <= 0f) return
        if (built != h) {
            built = h
            p.shader = android.graphics.LinearGradient(
                0f, if (fromTop) 0f else h,
                0f, if (fromTop) h else 0f,
                intArrayOf(0x16000000, 0x00000000), floatArrayOf(0f, 1f),
                android.graphics.Shader.TileMode.CLAMP
            )
        }
        c.drawRect(0f, 0f, width.toFloat(), h, p)
    }
}

/**
 * 行按压反馈：整行淡色覆盖，四边各留 2dp 让圆角卡片的边不露方角。
 * 用 Drawable 而不是 Ripple：水波纹是 Material 的语言，和这套金属拟物不搭。
 */
private class RowSelector(private val ctx: Context) : android.graphics.drawable.Drawable() {

    private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)

    override fun draw(c: android.graphics.Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        val d = ctx.resources.displayMetrics.density
        p.color = if (Skin.aqua) 0x1A1F3A5F else 0x12000000
        val v = 2f * d
        c.drawRoundRect(
            android.graphics.RectF(b.left.toFloat(), b.top + v, b.right.toFloat(), b.bottom - v),
            8f * d, 8f * d, p
        )
    }

    override fun setAlpha(a: Int) { }
    override fun setColorFilter(cf: android.graphics.ColorFilter?) { }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}

/** 内缩的发丝分割线：两端各让 16dp，不再从卡片边缘一路顶到另一边 */
private class HairlineDivider(private val ctx: Context) : android.graphics.drawable.Drawable() {

    private val p = android.graphics.Paint()

    override fun draw(c: android.graphics.Canvas) {
        val b = bounds
        if (b.width() <= 0) return
        val d = ctx.resources.displayMetrics.density
        val inset = 16f * d
        if (b.width() <= inset * 2) return
        p.color = if (Skin.aqua) 0x1C2A2E33 else 0x1A565A62
        // 0.75dp 在高密度屏上仍占满一个物理像素，不会因为取整而消失
        val h = maxOf(1f, 0.75f * d)
        c.drawRect(b.left + inset, b.top.toFloat(), b.right - inset, b.top + h, p)
    }

    override fun setAlpha(a: Int) { }
    override fun setColorFilter(cf: android.graphics.ColorFilter?) { }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}

class SongAdapter(
    private val ctx: Context,
    private val click: (Song, List<Song>) -> Unit
) : BaseAdapter() {

    var data: List<Song> = emptyList()
    var highlight: Long = -1L

    fun submit(list: List<Song>) {
        data = list
        notifyDataSetChanged()
    }

    override fun getCount(): Int = data.size
    override fun getItem(position: Int): Song = data[position]
    override fun getItemId(position: Int): Long = data[position].id
    override fun getView(position: Int, cv: View?, parent: ViewGroup?): View {
        val row = (cv as? SongRow) ?: SongRow(ctx)
        val song = data[position]
        row.bind(song, position, song.id == highlight)
        row.setOnClickListener { click(song, data) }
        return row
    }
}

class SongRow(ctx: Context) : FrameLayout(ctx) {
    private val bar = View(ctx)
    private val no = TextView(ctx)
    private val title = TextView(ctx)
    private val sub = TextView(ctx)
    private val dur = TextView(ctx)
    private val dl = DownloadButton(ctx)

    init {
        if (!Skin.aqua) minimumHeight = dp(58f)
        bar.setBackgroundColor(Skin.RED)
        bar.visibility = GONE
        addView(bar, LayoutParams(dp(3f), ViewGroup.LayoutParams.MATCH_PARENT))

        val host = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(11f), dp(8f), dp(10f), dp(8f))
        }
        addView(host, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        no.apply {
            textSize = 12f
            setTextColor(0x8082878F.toInt())
            gravity = Gravity.END
            typeface = Typeface.MONOSPACE
        }
        host.addView(no, LinearLayout.LayoutParams(dp(24f), ViewGroup.LayoutParams.WRAP_CONTENT))

        val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        host.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(8f)
            marginEnd = dp(8f)
        })

        title.apply {
            // TextView 的 textSize setter 本身就按 sp 解释，Design.Type 的数值可直接用
            textSize = Design.Type.TITLE
            setTextColor(Skin.INK)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        sub.apply {
            textSize = Design.Type.BODY_S
            setTextColor(Skin.TEXT_TERTIARY)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        texts.addView(title)
        texts.addView(sub)

        dur.apply {
            textSize = 11.5f
            setTextColor(0x6682878F.toInt())
            typeface = Typeface.MONOSPACE
        }
        host.addView(dur, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 下载键：排在时长右侧。点它只下载、不播放（子 View 消费了点击，行点击收不到）
        dl.onNeedPermission = { s ->
            val act = ctx as? MainActivity
            if (act != null) act.requestStorageFor(listOf(s)) else com.skeuo.music.util.Download.enqueue(listOf(s))
        }
        host.addView(dl, LinearLayout.LayoutParams(dp(30f), dp(34f)).apply {
            marginStart = dp(2f)
            marginEnd = dp(-2f)
        })
    }

    fun bind(s: Song, index: Int, selected: Boolean) {
        no.text = String.format(java.util.Locale.US, "%02d", index + 1)
        title.text = s.name
        sub.text = subtitle(s)
        dur.text = if (s.duration > 0) mmss(s.duration) else ""
        dl.bind(s)
        // 本地歌本来就在本机，行尾的下载键没有意义还容易误触
        dl.visibility = if (s.isLocal) GONE else VISIBLE
        bar.visibility = if (selected) VISIBLE else GONE
        title.setTextColor(if (selected) Skin.ACTION else Skin.TEXT_PRIMARY)
        setBackgroundColor(
            when {
                !selected -> Color.TRANSPARENT
                Skin.aqua -> 0x143B7DE0
                else -> 0x0FE64040
            }
        )
    }

    /**
     * 副行：普通歌单是「歌手 · 专辑」；每日推荐前面多一段推荐理由，
     * 用强调色标出来（"超 76% 人播放"这种），和官方 App 的信息层次一致。
     */
    private fun subtitle(s: Song): CharSequence {
        val tail = if (s.album.isEmpty()) s.artist
        else context.getString(R.string.w_song_artist_album, s.artist, s.album)
        // reason 可能是空串，也可能是服务端给的 "null"（解析层已挡，这里再兜一层）
        val reason = s.reason.trim()
        if (reason.isEmpty() || reason.equals("null", true)) return tail
        val text = context.getString(R.string.w_song_reason_tail, reason, tail)
        val ss = android.text.SpannableString(text)
        ss.setSpan(
            android.text.style.ForegroundColorSpan(Skin.ACTION),
            0, reason.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        return ss
    }
}

class CommentAdapter(ctx: Context) : BaseAdapter() {

    var data: List<Comment> = emptyList()

    fun submit(list: List<Comment>) {
        data = list
        notifyDataSetChanged()
    }

    private val ctx0 = ctx

    override fun getCount(): Int = data.size
    override fun getItem(position: Int): Comment = data[position]
    override fun getItemId(position: Int): Long = data[position].id
    override fun getView(position: Int, cv: View?, parent: ViewGroup?): View {
        val row = (cv as? CommentRow) ?: CommentRow(ctx0)
        row.bind(data[position])
        return row
    }
}

class CommentRow(ctx: Context) : LinearLayout(ctx) {
    private val avatar = ImageView(ctx)
    private val name = TextView(ctx)
    private val time = TextView(ctx)
    private val body = TextView(ctx)
    private val likes = TextView(ctx)

    init {
        orientation = HORIZONTAL
        setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
        avatar.apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            // 圆形占位底：没头像时也是一枚圆形银片，而不是灰方块
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                colors = intArrayOf(0xE6E8EA.toInt(), 0xC9CCD1.toInt())
                gradientType = android.graphics.drawable.GradientDrawable.LINEAR_GRADIENT
                setStroke(dp(0.8f), 0x6691959C)
            }
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: android.view.View, o: android.graphics.Outline) {
                    o.setOval(0, 0, v.width, v.height)
                }
            }
            clipToOutline = true
        }
        addView(avatar, LayoutParams(dp(38f), dp(38f)).apply { marginEnd = dp(10f) })

        val col = LinearLayout(ctx).apply { orientation = VERTICAL }
        addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val head = LinearLayout(ctx).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        col.addView(head)
        name.apply {
            textSize = Design.Type.BODY
            setTextColor(Skin.ACTION)
            typeface = Typeface.create(Typeface.DEFAULT_BOLD, Typeface.BOLD)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        time.apply {
            textSize = Design.Type.CAPTION
            setTextColor(Skin.TEXT_TERTIARY)
        }
        head.addView(name)
        head.addView(time)

        body.apply {
            textSize = Design.Type.BODY
            setTextColor(Skin.INK)
            setLineSpacing(0f, 1.15f)
        }
        col.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4f)
        })

        likes.apply {
            textSize = Design.Type.CAPTION
            setTextColor(Skin.TEXT_SECONDARY)
        }
        head.addView(likes, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(8f)
        })
    }

    fun bind(c: Comment) {
        name.text = c.user
        time.text = humanTime(c.time)
        body.text = c.content.trim()
        likes.text = if (c.likes > 0) context.getString(R.string.w_comment_likes, c.likes) else ""
        // 让读屏把头像读成"某某的头像"，而不是一句无信息的"图片"
        avatar.contentDescription = if (c.user.isBlank())
            context.getString(R.string.w_comment_avatar_fallback)
        else context.getString(R.string.w_comment_avatar_user, c.user)
        val url = pic(c.avatar, 80)
        if (url.isEmpty()) {
            // 清掉 tag：同位置上一行可能还有图在下载，回调回来时不能盖掉首字徽章
            avatar.tag = null
            avatar.setImageDrawable(
                MonogramDrawable(c.user, context.getString(R.string.w_monogram_fallback))
            )
        } else {
            avatar.setImageDrawable(null)
            Images.into(avatar, url, 80)
        }
    }
}

/**
 * 评论头像缺省态：用户名首字徽章。
 *
 * 没有头像 URL 时原本只剩背景那枚银色圆片，一屏评论的空头像长得一模一样，
 * 读起来分不出谁是谁。这里按用户名 hash 从 5 个低饱和雾面色里挑底色，
 * 中间写首字（中文取第一个字，英文取首字母大写），文字按底色亮度在深/浅之间选。
 * 纯 Canvas 绘制，只画一次圆 + 一个字，不进图片缓存，也不跟强调色抢位置。
 */
private class MonogramDrawable(name: String, private val fallback: String) : android.graphics.drawable.Drawable() {

    private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)

    private val bg = PALETTE[(name.hashCode() and 0x7FFFFFFF) % PALETTE.size]

    /** 亮底配深灰字，暗底配白字：徽章只有 38dp，不能靠细笔画硬撑对比度 */
    private val lightBg = luminance(bg) > 0.60f
    private val ink = if (lightBg) 0xFF343A42.toInt() else 0xFFFFFFFF.toInt()
    private val glyph = glyphOf(name, fallback)

    override fun draw(c: android.graphics.Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        val r = minOf(w, h) / 2f
        if (r <= 0f) return
        val cx = b.centerX().toFloat()
        val cy = b.centerY().toFloat()

        p.style = android.graphics.Paint.Style.FILL
        p.color = bg
        c.drawCircle(cx, cy, r, p)

        // 内圈一道极淡的描边：像压出来的珐琅章，而不是平涂色块
        p.style = android.graphics.Paint.Style.STROKE
        p.strokeWidth = maxOf(1f, r * 0.04f)
        p.color = if (lightBg) 0x24000000 else 0x33FFFFFF
        c.drawCircle(cx, cy, r - p.strokeWidth / 2f, p)

        p.style = android.graphics.Paint.Style.FILL
        p.color = ink
        p.textAlign = android.graphics.Paint.Align.CENTER
        p.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        p.textSize = h * 0.40f
        val fm = p.fontMetrics
        c.drawText(glyph, cx, cy - (fm.ascent + fm.descent) / 2f, p)
    }

    override fun setAlpha(a: Int) { }
    override fun setColorFilter(cf: android.graphics.ColorFilter?) { }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT

    private companion object {
        /** 灰蓝 / 豆沙 / 鼠尾草 / 驼色 / 钢灰，饱和度压到最低，避免和播放红、选中蓝打架 */
        val PALETTE = intArrayOf(
            0xFF9BA3AE.toInt(),
            0xFFA99A9B.toInt(),
            0xFF9AAAA0.toInt(),
            0xFFB0A38F.toInt(),
            0xFF747E8C.toInt(),
        )

        /** 加权亮度（0=黑，1=白），只用来决定文字配深色还是白色 */
        fun luminance(color: Int): Float {
            val r = (color shr 16 and 0xFF) / 255f
            val g = (color shr 8 and 0xFF) / 255f
            val b = (color and 0xFF) / 255f
            return 0.299f * r + 0.587f * g + 0.114f * b
        }

        /** 首字：中文取第一个字，英文大写；按码点切，表情/生僻字不会被截成半个字符 */
        fun glyphOf(name: String, fallback: String): String {
            val n = name.trim()
            if (n.isEmpty()) return fallback
            val first = n.substring(0, n.offsetByCodePoints(0, 1))
            val up = first.uppercase()
            return if (up.codePointCount(0, up.length) > 1) {
                String(Character.toChars(up.codePointAt(0)))
            } else {
                up
            }
        }
    }
}

class PlaylistAdapter(
    private val ctx: Context,
    private val click: (Playlist) -> Unit
) : BaseAdapter() {

    var data: List<Playlist> = emptyList()

    fun submit(list: List<Playlist>) {
        data = list
        notifyDataSetChanged()
    }

    override fun getCount(): Int = data.size
    override fun getItem(position: Int): Playlist = data[position]
    override fun getItemId(position: Int): Long = data[position].id
    override fun getView(position: Int, cv: View?, parent: ViewGroup?): View {
        val row = (cv as? PlaylistRow) ?: PlaylistRow(ctx)
        row.bind(data[position])
        row.setOnClickListener { click(data[position]) }
        return row
    }
}

class PlaylistRow(ctx: Context) : LinearLayout(ctx) {

    private val cover = ImageView(ctx)
    private val name = TextView(ctx)
    private val info = TextView(ctx)
    private val badge = TextView(ctx)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10f), dp(8f), dp(12f), dp(8f))

        cover.apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0x2282878F.toInt())
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: android.view.View, o: android.graphics.Outline) {
                    o.setRoundRect(0, 0, v.width, v.height, dp(if (Skin.aqua) 6f else 2f).toFloat())
                }
            }
            clipToOutline = true
        }
        addView(cover, LayoutParams(dp(if (Skin.aqua) 44f else 40f), dp(if (Skin.aqua) 44f else 40f)))

        val col = LinearLayout(ctx).apply { orientation = VERTICAL }
        addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(10f)
        })
        name.apply {
            textSize = Design.Type.BODY
            setTextColor(Skin.TEXT_PRIMARY)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        info.apply {
            textSize = Design.Type.BODY_S
            setTextColor(Skin.INK_SOFT)
            isSingleLine = true
        }
        col.addView(name)
        col.addView(info)

        badge.apply {
            textSize = Design.Type.CAPTION
            setTextColor(Skin.DANGER_TEXT)
        }
        addView(badge, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(6f)
        })
    }

    fun bind(p: Playlist) {
        name.text = p.name
        info.text = when {
            p.daily -> if (p.count > 0)
                context.getString(R.string.w_playlist_daily_count, p.count)
            else context.getString(R.string.w_playlist_daily_update)
            p.count > 0 -> {
                // 纯本地模式的专辑列表：年份排在前面，「按年份排序」一眼看得出来
                val hasYear = p.year.isNotEmpty()
                val hasCreator = p.creator.isNotEmpty()
                when {
                    hasYear && hasCreator -> context.getString(
                        R.string.w_playlist_year_count_creator, p.year, p.count, p.creator
                    )
                    hasYear -> context.getString(R.string.w_playlist_year_count, p.year, p.count)
                    hasCreator -> context.getString(R.string.w_playlist_count_creator, p.count, p.creator)
                    else -> context.getString(R.string.w_playlist_count, p.count)
                }
            }
            else -> if (p.creator.isNotEmpty()) p.creator else ""
        }
        badge.text = if (p.special == 5) context.getString(R.string.w_playlist_special_badge) else ""
        if (p.daily) {
            // 置顶位没有封面图，画一张日历小卡（顶条 + 日期），
            // 圆角形状与其它歌单封面一致，不会像贴纸一样突出来
            cover.setImageDrawable(DailyBadge(context.getString(R.string.w_daily_badge_label)))
        } else if (p.cover.isEmpty()) {
            // 本地专辑常没有封面：画一张唱片占位，别留一块灰色空方块
            cover.setImageDrawable(AlbumPlaceholder())
        } else {
            cover.setImageDrawable(null)
            Images.into(cover, pic(p.cover, 120), 120)
        }
    }

    /** 每日推荐的封面位：白瓷日历卡，顶上一道强调色条写「每日」，下面是大号日期 */
    private class DailyBadge(private val label: String) : android.graphics.drawable.Drawable() {
        private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val clip = android.graphics.Path()
        private val day = java.util.Calendar.getInstance()
            .get(java.util.Calendar.DAY_OF_MONTH).toString()

        override fun draw(c: android.graphics.Canvas) {
            val b = bounds
            if (b.width() <= 0 || b.height() <= 0) return
            val rect = android.graphics.RectF(b)
            val rad = dp(6f).toFloat()
            val head = rect.height() * 0.32f

            p.reset()
            p.isAntiAlias = true
            p.style = android.graphics.Paint.Style.FILL
            // 白瓷面：上白下浅灰，和列表里的白瓷卡片同一种质感
            p.shader = android.graphics.LinearGradient(
                0f, rect.top, 0f, rect.bottom,
                0xFFFFFFFF.toInt(), 0xFFEAECEF.toInt(), android.graphics.Shader.TileMode.CLAMP
            )
            c.drawRoundRect(rect, rad, rad, p)
            p.shader = null

            // 顶部色条：裁进圆角，不然上边两个角会溢出
            clip.reset()
            clip.addRoundRect(rect, rad, rad, android.graphics.Path.Direction.CW)
            c.save()
            c.clipPath(clip)
            p.color = Skin.RED
            c.drawRect(rect.left, rect.top, rect.right, rect.top + head, p)
            c.restore()

            // 描边：与歌单封面的发丝线一致
            p.style = android.graphics.Paint.Style.STROKE
            p.strokeWidth = dp(0.8f).toFloat()
            p.color = 0x409098A2
            c.drawRoundRect(rect, rad, rad, p)

            p.style = android.graphics.Paint.Style.FILL
            p.textAlign = android.graphics.Paint.Align.CENTER
            p.typeface = android.graphics.Typeface.create(
                android.graphics.Typeface.DEFAULT_BOLD, android.graphics.Typeface.BOLD
            )

            // 色条上的「每日」
            p.color = 0xFFFFFFFF.toInt()
            p.textSize = head * 0.60f
            var fm = p.fontMetrics
            c.drawText(label, rect.centerX(), rect.top + head / 2f - (fm.ascent + fm.descent) / 2f, p)

            // 日期
            p.color = Skin.TEXT_PRIMARY
            p.textSize = (rect.height() - head) * 0.66f
            fm = p.fontMetrics
            val midY = rect.top + head + (rect.height() - head) / 2f
            c.drawText(day, rect.centerX(), midY - (fm.ascent + fm.descent) / 2f, p)
        }

        override fun setAlpha(a: Int) {}
        override fun setColorFilter(cf: android.graphics.ColorFilter?) {}
        @Suppress("OVERRIDE_DEPRECATION")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }
}

/**
 * 无封面专辑/歌单的占位图：一张黑胶唱片（同心圆 + 中心孔 + 高光弧）。
 * 纯 Canvas 绘制，跟着皮肤换色；避免无封面时只剩一块灰色空方块。
 */
private class AlbumPlaceholder : android.graphics.drawable.Drawable() {
    private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)

    override fun draw(c: android.graphics.Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = b.centerX().toFloat()
        val cy = b.centerY().toFloat()
        val r = minOf(w, h) * 0.42f

        // 盘面
        p.style = android.graphics.Paint.Style.FILL
        p.color = if (Skin.aqua) 0xFF2E3238.toInt() else 0xFF33363B.toInt()
        c.drawCircle(cx, cy, r, p)
        // 外圈描边
        p.style = android.graphics.Paint.Style.STROKE
        p.strokeWidth = dp(0.8f).toFloat()
        p.color = 0x669AA1AA
        c.drawCircle(cx, cy, r, p)
        // 音槽
        p.strokeWidth = dp(0.5f).toFloat()
        p.color = 0x2FFFFFFF
        c.drawCircle(cx, cy, r * 0.74f, p)
        c.drawCircle(cx, cy, r * 0.60f, p)
        // 中心标签
        p.style = android.graphics.Paint.Style.FILL
        p.color = Skin.RED
        c.drawCircle(cx, cy, r * 0.34f, p)
        // 中心孔
        p.color = if (Skin.aqua) 0xFFD5D9DE.toInt() else 0xFFF2F3F5.toInt()
        c.drawCircle(cx, cy, r * 0.07f, p)
    }

    override fun setAlpha(a: Int) {}
    override fun setColorFilter(cf: android.graphics.ColorFilter?) {}
    @Suppress("OVERRIDE_DEPRECATION")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}
