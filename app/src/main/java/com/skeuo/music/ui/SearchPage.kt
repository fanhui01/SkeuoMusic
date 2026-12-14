package com.skeuo.music.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.skeuo.music.R
import com.skeuo.music.api.Api
import com.skeuo.music.player.Player
import com.skeuo.music.util.LocalLibrary
import com.skeuo.music.util.Prefs
import com.skeuo.music.util.Tasks
import com.skeuo.music.util.dp
import com.skeuo.music.util.sp
import com.skeuo.music.util.toast

/** 搜索页：拟物凹槽搜索框 + 结果列表（触底自动加载下一页） */
@SuppressLint("ViewConstructor") // 代码构造，无 XML 布局
class SearchPage(private val host: MainActivity) : LinearLayout(host), SkeuoPage {

    private val input = EditText(host)
    private val btnGo = SkeuButton(host)
    private val list = ListView(host)
    private val skeleton = SkeletonView(host)
    private val status = HintView(host)
    private val adapter = SongAdapter(host) { song, data ->
        val idx = data.indexOfFirst { it.id == song.id }
        Player.start(host, data, if (idx >= 0) idx else 0)
        hideKey()
        host.showAnimated(0)
    }

    private var keyword = ""
    private var offset = 0
    private var loading = false
    private var exhausted = false
    /** 请求代次：换关键词后旧请求的结果必须丢弃 */
    private var gen = 0

    init {
        orientation = VERTICAL
        setPadding(dp(12f), dp(10f), dp(12f), dp(6f))

        val field = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = Skin.groove(host)
            setPadding(dp(10f), dp(Design.Space.XS), dp(Design.Space.S), dp(Design.Space.XS))
        }
        addView(field, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46f)))

        // 聚焦时给凹槽描一圈强调色：搜索框原本只有光标在闪，看不出"已经进入输入状态"
        val ring = FocusRing(host)
        field.foreground = ring
        input.setOnFocusChangeListener { _, has -> ring.animateTo(if (has) 255 else 0) }

        input.apply {
            setBackgroundColor(Color.TRANSPARENT)
            textSize = Design.Type.TITLE
            setTextColor(Skin.INK)
            // paper 的 TEXT_TERTIARY 只有 25% 不透明度，提示文字太淡；纸面改用次级色
            setHintTextColor(if (Skin.paper) Skin.TEXT_SECONDARY else Skin.TEXT_TERTIARY)
            hint = context.getString(R.string.search_hint)
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_FILTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, id, _ ->
                if (id == EditorInfo.IME_ACTION_SEARCH || id == EditorInfo.IME_ACTION_DONE) { go(); true } else false
            }
        }
        field.addView(input)

        btnGo.apply {
            icon = Icons.SEARCH
            iconSizeDp = 19f
            radiusDp = 14f
            primary = true
            onClick = { go() }
        }
        field.addView(btnGo, LinearLayout.LayoutParams(dp(58f), dp(36f)).apply { marginStart = dp(6f) })

        status.visibility = GONE
        status.setOnClickListener {
            if (keyword.isNotEmpty()) go()
        }
        addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        styleList(host, list)
        list.adapter = adapter
        val card = CardHost(host, 12f)
        card.addView(list, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        card.addView(skeleton, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(10f) })
        list.setOnScrollListener(EndlessScroll {
            if (!exhausted && adapter.count > 0) load(false)
        })
    }

    /** 纯本地模式的空态：未输入时铺全部已扫描歌曲，按歌手名排序 */
    private fun showLocalDefault() {
        if (!Prefs.localMode) return
        val all = LocalLibrary.songs().sortedWith(
            Comparator<com.skeuo.music.api.Song> { a, b ->
                val r = String.CASE_INSENSITIVE_ORDER.compare(
                    a.artist.ifEmpty { "\uffff" }, b.artist.ifEmpty { "\uffff" })
                if (r != 0) r else String.CASE_INSENSITIVE_ORDER.compare(a.name, b.name)
            }
        )
        keyword = ""
        offset = 0
        exhausted = true
        loading = false
        skeleton.hide()
        adapter.submit(all)
        status.isClickable = false
        status.visibility = VISIBLE
        status.text = if (all.isEmpty()) context.getString(R.string.search_local_empty_hint)
                      else context.getString(R.string.search_local_stats_sorted, all.size)
    }

    /** 切模式时由 Activity 调用：本地模式铺默认列表，在线模式清空残留 */
    fun refreshForMode() {
        if (Prefs.localMode) showLocalDefault()
        else if (input.text.toString().trim().isEmpty()) {
            keyword = ""
            adapter.submit(emptyList())
            status.isClickable = false
            status.visibility = GONE
        }
    }

    private fun go() {
        val kw = input.text.toString().trim()
        if (kw.isEmpty()) {
            // 本地模式下清空关键词相当于「回到全部歌曲」，不弹提示
            if (Prefs.localMode) { showLocalDefault(); hideKey() }
            else toast(context.getString(R.string.search_enter_keyword))
            return
        }
        hideKey()
        keyword = kw
        offset = 0
        exhausted = false
        gen++
        status.isClickable = false
        adapter.submit(emptyList())
        load(true)
    }

    private fun load(first: Boolean) {
        // 翻页不叠加；但用户重新搜索（first）必须能打断正在进行的旧请求
        if (!first && (loading || exhausted)) return
        // 纯本地模式：只查内存曲库，一次给全，不分页也不联网
        if (Prefs.localMode) {
            loading = false
            skeleton.hide()
            val res = LocalLibrary.search(keyword)
            adapter.submit(res)
            offset = res.size
            exhausted = true
            status.isClickable = false
            status.visibility = VISIBLE
            status.text = if (res.isEmpty()) context.getString(R.string.search_no_results)
                          else context.getString(R.string.search_local_count, res.size)
            return
        }
        val mine = gen
        loading = true
        // 只有新搜索才铺骨架；翻页时上面已经有内容，再加骨架会闪
        if (first) skeleton.show()
        status.isClickable = false
        status.visibility = VISIBLE
        status.text = context.getString(R.string.search_searching)
        Tasks.then(
            work = { Api.search(keyword, offset, 30) },
            ok = { res ->
                if (mine != gen) return@then
                loading = false
                skeleton.hide()
                status.isClickable = false
                if (res.isEmpty()) {
                    exhausted = true
                    status.text = context.getString(
                        if (adapter.count == 0) R.string.search_no_results else R.string.search_no_more
                    )
                    return@then
                }
                offset += res.size
                if (res.size < 30) exhausted = true
                adapter.submit(adapter.data + res)
                status.text = ""
            },
            fail = { _ ->
                if (mine != gen) return@then
                loading = false
                skeleton.hide()
                status.text = context.getString(R.string.search_failed_retry)
                status.isClickable = true
            }
        )
    }

    override fun onShow() {
        // 本地模式：未输入关键词时把空白区填成已扫描歌曲，避免一大片空列表
        if (Prefs.localMode && input.text.toString().trim().isEmpty()) showLocalDefault()
    }

    override fun onHide() {
        hideKey()
    }

    private fun hideKey() {
        val imm = host.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(input.windowToken, 0)
    }

    private class EndlessScroll(private val onEnd: () -> Unit) : android.widget.AbsListView.OnScrollListener {
        override fun onScrollStateChanged(view: android.widget.AbsListView?, state: Int) {}
        override fun onScroll(
            view: android.widget.AbsListView?, first: Int, visible: Int, total: Int
        ) {
            if (first + visible >= total - 3 && total > 0) onEnd()
        }
    }
}

/**
 * 搜索框聚焦描边。
 *
 * 画在 foreground 上（子 View 之后绘制），只描边不挡内容，也不参与布局；
 * 透明度用一段短动画过渡，键盘弹起时不会"啪"地出现一圈线。
 */
private class FocusRing(private val ctx: Context) : android.graphics.drawable.Drawable() {

    private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
    }
    private var a = 0

    fun animateTo(target: Int) {
        android.animation.ValueAnimator.ofInt(a, target).apply {
            duration = Motion.FAST
            interpolator = Motion.STANDARD
            addUpdateListener { a = it.animatedValue as Int; invalidateSelf() }
            start()
        }
    }

    override fun draw(c: android.graphics.Canvas) {
        if (a <= 0) return
        val b = bounds
        if (b.width() <= 0) return
        val inset = ctx.dp(1f).toFloat()
        val rad = ctx.dp(14f).toFloat()
        p.strokeWidth = ctx.dp(1.4f).toFloat()
        p.color = Skin.accent
        p.alpha = a
        c.drawRoundRect(
            android.graphics.RectF(
                b.left + inset, b.top + inset,
                b.right - inset, b.bottom - inset
            ), rad, rad, p
        )
    }

    override fun setAlpha(alpha: Int) { a = alpha; invalidateSelf() }
    override fun getAlpha(): Int = a
    override fun setColorFilter(cf: android.graphics.ColorFilter?) { }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}
