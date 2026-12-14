package com.skeuo.music.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.skeuo.music.R
import com.skeuo.music.api.Api
import com.skeuo.music.player.Player
import com.skeuo.music.util.Images
import com.skeuo.music.util.Tasks
import com.skeuo.music.util.dp
import com.skeuo.music.util.pic
import com.skeuo.music.util.toast

/**
 * 专辑页：封面 + 专辑名 + 曲目列表。
 * 从唱片机左下角的「唱片套」按钮进入；点曲目即以整张专辑为队列播放。
 */
@SuppressLint("ViewConstructor") // 代码构造，无 XML 布局
class AlbumPage(private val host: MainActivity) : LinearLayout(host), SkeuoPage {

    private val cover = ImageView(host)
    private val vinyl = VinylView(host)
    private val name = TextView(host)
    private val info = TextView(host)
    private val list = ListView(host)
    private val skeleton = SkeletonView(host)
    /** 空态 / 错误态提示：叠在列表卡片最上层，不占独立一行 */
    private val status = HintView(host)
    private val adapter = SongAdapter(host) { song, data ->
        val idx = data.indexOfFirst { it.id == song.id }
        Player.start(host, data, if (idx >= 0) idx else 0)
        host.showAnimated(0)
    }

    private var albumId = 0L
    private var songs: List<com.skeuo.music.api.Song> = emptyList()
    private val playAll = SkeuButton(host)
    private val dlAll = com.skeuo.music.ui.SkeuButton(host)
    /** 纯本地模式下的专辑不需要「下载」键：文件本来就在本机 */
    private var localAlbum = false
    /** 320dp 紧凑屏：缩封面和圆键，给标题留出可读宽度 */
    private val compact = resources.configuration.screenWidthDp < 360

    init {
        orientation = VERTICAL
        setPadding(dp(12f), dp(10f), dp(12f), dp(8f))

        val header = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = Skin.card(host, 16f)
            setPadding(dp(10f), dp(10f), dp(12f), dp(10f))
        }
        addView(header, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        cover.apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = android.graphics.drawable.GradientDrawable().apply {
                setShape(if (Skin.aqua) android.graphics.drawable.GradientDrawable.OVAL
                        else android.graphics.drawable.GradientDrawable.RECTANGLE)
                cornerRadius = dp(8f).toFloat()
                setColor(0x2282878F)
            }
            // 拟物（灰蓝）主题下封面裁成圆形，像一张小唱片，和整机的唱盘意象一致；
            // 纸白主题保持圆角方形。outline 动态读主题，切主题后 invalidateOutline 即可。
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) {
                    if (Skin.aqua) o.setOval(0, 0, v.width, v.height)
                    else o.setRoundRect(0, 0, v.width, v.height, dp(8f).toFloat())
                }
            }
            clipToOutline = true
        }
        // 封面 88dp（320dp 紧凑屏 72dp），后面垫一张黑胶：FrameLayout 比封面宽 14dp，
        // 封面靠右盖住唱片，唱片从封面左侧露出月牙边。
        val coverDp = if (compact) 72f else 88f
        val vinylDp = if (compact) 68f else 84f
        val boxDp = if (compact) 84f else 102f
        val coverBox = FrameLayout(host)
        coverBox.addView(vinyl, FrameLayout.LayoutParams(dp(vinylDp), dp(vinylDp), Gravity.START or Gravity.CENTER_VERTICAL))
        coverBox.addView(cover, FrameLayout.LayoutParams(dp(coverDp), dp(coverDp), Gravity.END or Gravity.CENTER_VERTICAL))
        header.addView(coverBox, LinearLayout.LayoutParams(dp(boxDp), dp(coverDp)))

        val col = LinearLayout(host).apply { orientation = VERTICAL }
        header.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(if (compact) 8f else 12f)
        })
        name.apply {
            textSize = Design.Type.TITLE
            setTextColor(Skin.INK)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT_BOLD, android.graphics.Typeface.BOLD)
        }
        info.apply {
            textSize = Design.Type.BODY_S
            setTextColor(Skin.TEXT_TERTIARY)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        col.addView(name)
        col.addView(info)

        // 播放整张：与点第一首完全相同的起播逻辑
        playAll.apply {
            text = ""
            icon = Icons.PLAY
            iconSizeDp = 18f
            circle = true
            primary = true
            contentDescription = context.getString(R.string.album_play_all_desc)
            onClick = {
                if (songs.isEmpty()) {
                    toast(context.getString(R.string.album_no_playable_songs))
                } else {
                    Player.start(host, songs, 0)
                    host.showAnimated(0)
                }
            }
        }
        val btn = if (compact) 34f else 38f
        header.addView(playAll, LinearLayout.LayoutParams(dp(btn), dp(btn)).apply {
            marginStart = dp(if (compact) 4f else 8f)
        })

        // 整张下载：专辑只有十几首，一次点完比逐行点省事
        dlAll.apply {
            text = context.getString(R.string.album_download)
            textSizeSp = 11.5f
            radiusDp = 9f
            onClick = {
                if (songs.isEmpty()) {
                    toast(context.getString(R.string.album_no_downloadable_songs))
                } else {
                    val act = host
                    if (com.skeuo.music.util.Download.needsPermission()) {
                        act.requestStorageFor(songs)
                        toast(context.getString(R.string.album_storage_permission_needed))
                    } else {
                        val n = com.skeuo.music.util.Download.enqueue(songs)
                        toast(
                            if (n > 0) context.getString(R.string.album_added_to_download_queue, n)
                            else context.getString(R.string.album_all_already_downloaded)
                        )
                    }
                }
            }
        }
        header.addView(dlAll, LinearLayout.LayoutParams(dp(if (compact) 44f else 52f), dp(if (compact) 32f else 34f)).apply {
            marginStart = dp(if (compact) 4f else 6f)
        })

        styleList(host, list)
        list.adapter = adapter
        val card = CardHost(host, 14f)
        card.addView(list, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        card.addView(skeleton, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        // 状态提示最后加：叠在列表与骨架之上；HintView 的图标按自身顶部定位，
        // 所以保持 wrap_content 再垂直居中，不能拉成 MATCH_PARENT
        status.visibility = GONE
        card.addView(status, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL
        ).apply {
            leftMargin = dp(8f)
            rightMargin = dp(8f)
        })
        addView(card, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(10f) })
    }

    fun open(id: Long) {
        // 先落 id：即使 id 非法，也要让上一条请求的回调失效
        localAlbum = false
        albumId = id
        dlAll.visibility = VISIBLE
        if (id <= 0) {
            songs = emptyList()
            name.text = context.getString(R.string.album_no_album_info)
            info.text = ""
            cover.setImageDrawable(null)
            adapter.submit(emptyList())
            skeleton.hide()
            showHint(context.getString(R.string.album_no_album_info), retry = false)
            return
        }
        songs = emptyList()
        adapter.submit(emptyList())
        adapter.highlight = Player.current()?.id ?: -1L
        name.text = context.getString(R.string.album_loading)
        info.text = ""
        cover.setImageDrawable(null)
        skeleton.show()
        hideHint()
        Tasks.then(
            work = { Api.album(id) },
            ok = { a ->
                // 换了专辑：新的请求已经自己 show 过骨架，这里不能去收
                if (albumId != id) return@then
                // 骨架必须无条件收掉：以前放在"用户已经离开本页"的 return 之后，
                // 晚到的响应会让骨架永远停在显示状态，再进来看到的一直是"正在载入…"
                skeleton.hide()
                // 只认“还是这张专辑”不够：用户可能已经返回唱机页，
                // 晚到的响应会把唱机页的标题改成专辑名
                if (host.current != 4) return@then
                if (a == null) {
                    name.text = context.getString(R.string.album_load_failed)
                    songs = emptyList()
                    adapter.submit(emptyList())
                    showHint(context.getString(R.string.album_load_failed_retry), retry = true)
                    return@then
                }
                render(a)
            },
            fail = {
                if (albumId == id) {
                    skeleton.hide()
                    name.text = context.getString(R.string.album_load_failed)
                    songs = emptyList()
                    adapter.submit(emptyList())
                    showHint(context.getString(R.string.album_load_failed_retry), retry = true)
                    toast(context.getString(R.string.album_load_failed_toast, it.message))
                }
            }
        )
    }

    /**
     * 纯本地模式：曲目、封面、年份都已在曲库索引里，直接渲染，一条网络请求都不发。
     * 走与在线专辑完全相同的布局与列表控件，只是取数来源不同。
     */
    fun openLocal(album: com.skeuo.music.util.LocalLibrary.Album) {
        localAlbum = true
        albumId = album.id
        skeleton.hide()
        render(album.toApiAlbum())
    }

    private fun render(a: Api.Album) {
        name.text = a.name
        info.text = when {
            a.artist.isNotEmpty() && a.year.isNotEmpty() ->
                context.getString(R.string.album_info_artist_year, a.artist, a.year, a.songs.size)
            a.artist.isNotEmpty() ->
                context.getString(R.string.album_info_with_prefix, a.artist, a.songs.size)
            a.year.isNotEmpty() ->
                context.getString(R.string.album_info_with_prefix, a.year, a.songs.size)
            else -> context.getString(R.string.album_info_count, a.songs.size)
        }
        Images.into(cover, pic(a.pic, 300), 300)
        songs = a.songs
        adapter.submit(a.songs)
        adapter.highlight = Player.current()?.id ?: -1L
        dlAll.visibility = if (localAlbum) GONE else VISIBLE
        if (a.songs.isEmpty()) showHint(context.getString(R.string.album_empty_songs), retry = false) else hideHint()
        host.setNavTitle(a.name)
    }

    /** 列表卡片上的状态提示：加载失败可点重试；无专辑信息 / 空专辑不可点 */
    private fun showHint(msg: String, retry: Boolean) {
        status.text = msg
        status.visibility = VISIBLE
        status.isClickable = retry
        status.setOnClickListener(if (retry) View.OnClickListener {
            val id = albumId
            if (id > 0) open(id)
        } else null)
    }

    private fun hideHint() {
        status.visibility = GONE
        status.isClickable = false
        status.setOnClickListener(null)
        status.text = ""
    }

    override fun onHide() { }

    override fun onShow() {
        // 主题可能在设置页被切换，而本页是缓存 View 不重建；重算封面裁剪形状与黑胶配色
        cover.invalidateOutline()
        vinyl.invalidate()
        adapter.highlight = Player.current()?.id ?: -1L
        adapter.notifyDataSetChanged()
    }
}

/**
 * 封面后面露出的半张黑胶：纯 Canvas 绘制，不用 Bitmap。
 * 盘体近黑 + 盘沿冷色高光 + 3 圈淡音槽 + 中心小孔；纸白 / 灰蓝 / 深色都能和卡片底分开。
 */
private class VinylView(context: Context) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        val r = minOf(w, h) / 2f - dp(0.5f)

        // 盘体：近黑；深色主题再用更暗一档，避免和 RAISED 卡片面糊在一起
        p.style = Paint.Style.FILL
        p.color = if (Skin.dark) 0xFF06070A.toInt() else 0xFF0D0F13.toInt()
        c.drawCircle(cx, cy, r, p)

        // 盘沿高光：给黑胶一圈冷边，深色主题下尤其需要
        p.style = Paint.Style.STROKE
        p.strokeWidth = dp(1f).toFloat()
        p.color = if (Skin.dark) 0x66A7B0BF.toInt() else 0x4D9AA1AC.toInt()
        c.drawCircle(cx, cy, r - dp(0.5f).toFloat(), p)

        // 3 圈淡音槽
        p.strokeWidth = dp(0.8f).toFloat()
        p.color = if (Skin.dark) 0x33D6DEEB.toInt() else 0x29FFFFFF
        c.drawCircle(cx, cy, r * 0.86f, p)
        c.drawCircle(cx, cy, r * 0.72f, p)
        c.drawCircle(cx, cy, r * 0.58f, p)

        // 左上角一道极淡的盘面反光，沿用整机“光从左上来”的约定
        p.strokeWidth = dp(1.2f).toFloat()
        p.color = 0x26FFFFFF
        val rr = r * 0.88f
        c.drawArc(cx - rr, cy - rr, cx + rr, cy + rr, 185f, 65f, false, p)

        // 中心小孔：浅灰孔点
        p.style = Paint.Style.FILL
        p.color = 0xFFB9BEC7.toInt()
        c.drawCircle(cx, cy, r * 0.07f, p)
    }
}
