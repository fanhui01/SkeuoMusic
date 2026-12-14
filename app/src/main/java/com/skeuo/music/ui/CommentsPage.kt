package com.skeuo.music.ui

import android.annotation.SuppressLint
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.skeuo.music.R
import com.skeuo.music.api.Api
import com.skeuo.music.api.Comment
import com.skeuo.music.player.Player
import com.skeuo.music.util.LocalLibrary
import com.skeuo.music.util.Tasks
import com.skeuo.music.util.dp
import com.skeuo.music.util.sp

/** 评论页：跟随当前播放歌曲自动加载热门 + 最新评论 */
@SuppressLint("ViewConstructor") // 代码构造，无 XML 布局
class CommentsPage(private val host: MainActivity) : LinearLayout(host), SkeuoPage {

    private val headline = TextView(host)
    private val btnRefresh = SkeuButton(host)
    private val list = ListView(host)
    private val skeleton = SkeletonView(host)
    private val status = HintView(host)
    private val adapter = CommentAdapter(host)
    private var songId = -1L
    private var offset = 0
    private var loading = false
    private var exhausted = false
    /** 本地歌已经确认匹配不到网易云：别每次进页面都再搜一次 */
    private var matchedEmpty = false
    /** 请求代次：换歌后旧请求晚到的结果必须丢弃 */
    private var gen = 0
    private val PAGE = 20

    private val watcher: (Int, String) -> Unit = { ev, _ ->
        if (ev == Player.EV_QUEUE || ev == Player.EV_STATE) sync()
    }

    init {
        orientation = VERTICAL
        setPadding(dp(12f), dp(10f), dp(12f), dp(6f))

        val head = LinearLayout(host).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        addView(head, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        headline.apply {
            textSize = Design.Type.BODY
            setTextColor(Skin.INK)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        head.addView(headline)
        btnRefresh.apply {
            text = ""
            icon = Icons.REFRESH
            iconSizeDp = 17f
            circle = true
            // 主动刷新要允许重新匹配：否则确认「暂无评论」后就再也刷不出来
            onClick = { matchedEmpty = false; reload(true) }
        }
        head.addView(btnRefresh, LinearLayout.LayoutParams(dp(38f), dp(38f)).apply { marginStart = dp(8f) })

        addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        status.setOnClickListener {
            matchedEmpty = false
            reload(true)
        }
        status.isClickable = false

        styleList(host, list)
        list.adapter = adapter
        val card = CardHost(host, 12f)
        card.addView(list, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        card.addView(skeleton, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(4f) })
        list.setOnScrollListener(object : android.widget.AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: android.widget.AbsListView?, state: Int) {}
            override fun onScroll(view: android.widget.AbsListView?, first: Int, visible: Int, total: Int) {
                if (!exhausted && total > 0 && first + visible >= total - 3) reload(false)
            }
        })
        sync()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        sync()
    }

    override fun onShow() {
        Player.watch(watcher)
        sync()
        if (adapter.count == 0 && !loading && !matchedEmpty) reload(true)
    }

    override fun onHide() {
        Player.unwatch(watcher)
    }

    private fun sync() {
        val song = Player.current()
        headline.text = song?.let { context.getString(R.string.comments_headline_format, it.name, it.artist) }
            ?: context.getString(R.string.comments_no_song_playing)
        val id = song?.id ?: -1L
        if (id != songId) {
            songId = id
            matchedEmpty = false
            reload(true)
        }
    }

    /**
     * 纯本地模式下 [songId] 是本地曲库分配的高位 id，不能直接拿去拼 R_SO_4_。
     * 先按曲库里缓存的匹配结果取网易云 id；没匹配过才联网搜一次（这是本地模式
     * 唯一允许的联网增强），失败或未命中一律显示「暂无评论」。
     */
    fun reload(reset: Boolean) {
        val song = Player.current()
        if (song == null) {
            gen++
            loading = false
            skeleton.hide()
            status.text = context.getString(R.string.comments_play_song_first)
            status.isClickable = false
            adapter.submit(emptyList())
            return
        }
        if (song.isLocal) {
            val cached = LocalLibrary.neteaseIdOf(song.id)
            if (cached > 0) { loadWith(cached, reset); return }
            if (matchedEmpty) { status.text = context.getString(R.string.comments_empty); status.isClickable = false; return }
            if (reset) {
                gen++
                offset = 0
                exhausted = false
                adapter.submit(emptyList())
                skeleton.show()
            }
            val mine = gen
            loading = true
            status.text = context.getString(R.string.comments_matching_netease)
            status.isClickable = false
            LocalLibrary.resolveNetease(song) { nid ->
                if (mine != gen) return@resolveNetease
                loading = false
                skeleton.hide()
                if (nid <= 0) {
                    matchedEmpty = true
                    status.text = context.getString(R.string.comments_empty)
                    status.isClickable = false
                } else {
                    loadWith(nid, true)
                }
            }
            return
        }
        loadWith(song.id, reset)
    }

    private fun loadWith(id: Long, reset: Boolean) {
        // 翻页请求进行中就不再叠加；但换歌（reset）必须能打断旧请求
        if (!reset && (loading || exhausted)) return
        if (reset) {
            gen++
            offset = 0
            exhausted = false
            adapter.submit(emptyList())
            // 换歌 / 首次进入：先铺骨架，避免整块空白等网络
            skeleton.show()
        }
        val mine = gen
        loading = true
        status.text = context.getString(R.string.comments_loading)
        status.isClickable = false
        Tasks.then(
            work = { Api.comments(id, offset, PAGE) },
            ok = { pair ->
                if (mine != gen) return@then
                loading = false
                skeleton.hide()
                val got: List<Comment> = pair.first
                if (got.isEmpty()) {
                    exhausted = true
                    status.text = context.getString(
                        if (adapter.count == 0) R.string.comments_no_comments_song else R.string.comments_no_more
                    )
                    status.isClickable = false
                    return@then
                }
                // 服务端按 offset 分页，热门评论只在首页附带，不能把热门条数算进 offset
                offset += PAGE
                status.text = ""
                status.isClickable = false
                adapter.submit(adapter.data + got)
            },
            fail = { _ ->
                if (mine != gen) return@then
                loading = false
                skeleton.hide()
                status.visibility = android.view.View.VISIBLE
                status.text = context.getString(R.string.comments_load_failed_retry)
                status.isClickable = true
            }
        )
    }
}
