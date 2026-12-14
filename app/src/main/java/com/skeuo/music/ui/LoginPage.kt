package com.skeuo.music.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import com.skeuo.music.R
import com.skeuo.music.api.Api
import com.skeuo.music.api.Likes
import com.skeuo.music.api.Playlist
import com.skeuo.music.api.Song
import com.skeuo.music.player.Player
import com.skeuo.music.util.Images
import com.skeuo.music.util.LocalLibrary
import com.skeuo.music.util.Prefs
import com.skeuo.music.util.Qr
import com.skeuo.music.util.Tasks
import com.skeuo.music.util.dp
import com.skeuo.music.util.pic
import com.skeuo.music.util.sp
import com.skeuo.music.util.toast
import java.util.Arrays

/**
 * 「我的」页：
 *  · 未登录：扫码 / 手机号密码 / Cookie 三种登录
 *  · 已登录：个人信息 + 账号内歌单列表
 *  · 点歌单 → 歌单详情（歌曲列表，点击即播）
 */
@SuppressLint("ViewConstructor") // 代码构造，无 XML 布局
class LoginPage(private val host: MainActivity) : LinearLayout(host), SkeuoPage {

    private val handler = Handler(Looper.getMainLooper())
    private var unikey = ""
    private var polls = 0
    /** 二维码代次：连点刷新/退出后，旧请求的回调不能再改 unikey 或触发登录 */
    private var qrGen = 0

    private lateinit var loginScroll: ScrollView
    private lateinit var loginInner: LinearLayout
    private lateinit var profileRoot: LinearLayout
    private lateinit var profileList: ListView
    private lateinit var profileInfo: TextView
    /** 在线模式的账号信息头（头像/昵称/退出登录） */
    private lateinit var accountHeader: LinearLayout
    /** 纯本地模式的曲库头（标题/统计/重新扫描），与账号头互斥显示 */
    private lateinit var localHeader: LinearLayout
    private lateinit var localState: TextView
    private lateinit var playlistTitle: TextView
    private lateinit var avatarView: ImageView
    private lateinit var nickView: TextView
    private lateinit var detailRoot: LinearLayout
    private lateinit var detailTitle: TextView
    private lateinit var detailList: ListView

    private lateinit var playlistAdapter: PlaylistAdapter
    private lateinit var detailAdapter: SongAdapter

    private val playlistSkeleton = SkeletonView(host)
    private val detailSkeleton = SkeletonView(host)

    private var playlists: List<Playlist> = emptyList()
    private var loadingPlaylists = false
    private var inDetail = false
    private var detailPlaylistId = 0L
    /** 当前详情页是不是「每日推荐」（它没有歌单 id，走单独的加载分支） */
    private var detailDaily = false
    /** 当日推荐曲目缓存：列表置顶位与详情页共用，进详情可秒开 */
    private var dailySongs: List<Song> = emptyList()
    private var loadingDaily = false
    /** 缓存属于哪一天：过了 0 点就作废重拉 */
    private var dailyDate = ""

    /** 推荐日是「每天 6:00」换批：凌晨 0~6 点仍算前一天的推荐 */
    private fun today(): String {
        val c = java.util.Calendar.getInstance()
        if (c.get(java.util.Calendar.HOUR_OF_DAY) < 6) c.add(java.util.Calendar.DAY_OF_YEAR, -1)
        return "${c.get(java.util.Calendar.YEAR)}${c.get(java.util.Calendar.MONTH)}${c.get(java.util.Calendar.DAY_OF_MONTH)}"
    }
    /** 页面是否可见：不可见时绝不继续轮询扫码状态（否则退出页面后还在偷偷联网） */
    private var visible = false

    /** 未登录页当前模式：0 扫码 / 1 手机号 / 2 Cookie */
    private var loginMode = 0
    private var modeQrBtn: SkeuButton? = null
    private var modePhoneBtn: SkeuButton? = null
    private var modeCookieBtn: SkeuButton? = null
    private var qrPanel: LinearLayout? = null
    private var phonePanel: LinearLayout? = null
    private var cookiePanel: LinearLayout? = null

    // 登录控件在 init → buildLogin 里创建；声明必须放在 init 之前，避免初始化顺序把引用重置为 null
    private var qrImage: ImageView? = null
    private var qrStatus: TextView? = null
    private var phoneInput: EditText? = null
    private var pwdInput: EditText? = null
    private var cookieInput: EditText? = null

    init {
        orientation = VERTICAL
        buildLoginArea()
        buildProfileArea()
        buildDetailArea()
        rebuild()
    }

    /* ---------------- 结构 ---------------- */

    /**
     * 「我的」页不再放设置键：右滑进入设置（见 MainActivity 的滑动手势）。
     * 这里只维护歌单详情的返回键，统一摆到标题条左上角。
     */
    private fun updateNav() {
        if (Prefs.logged && inDetail) host.setNavBack { closeDetail() } else host.setNavBack(null)
    }

    private fun buildLoginArea() {
        loginScroll = ScrollView(host).apply {
            setBackgroundColor(Color.TRANSPARENT)
            isVerticalScrollBarEnabled = false
        }
        loginInner = LinearLayout(host).apply {
            orientation = VERTICAL
            setPadding(dp(14f), dp(12f), dp(14f), dp(10f))
        }
        loginScroll.addView(loginInner, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        buildLogin(loginInner)
        addView(loginScroll, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun buildProfileArea() {
        profileRoot = LinearLayout(host).apply {
            orientation = VERTICAL
            setPadding(dp(14f), dp(12f), dp(14f), dp(8f))
        }

        // 纯本地模式的头部：与账号信息头互斥，不会同时出现两套内容
        localHeader = LinearLayout(host).apply {
            orientation = VERTICAL
            background = Skin.infoPlate(host, 14f)
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
        }
        localHeader.addView(TextView(host).apply {
            text = context.getString(R.string.login_local_library)
            textSize = 16f
            setTextColor(Skin.INK)
            typeface = android.graphics.Typeface.create(
                android.graphics.Typeface.DEFAULT_BOLD, android.graphics.Typeface.BOLD
            )
        })
        localState = TextView(host).apply {
            textSize = 11.5f
            setTextColor(Skin.INK_SOFT)
        }
        localHeader.addView(localState, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(22f)))
        localHeader.addView(SkeuButton(host).apply {
            text = context.getString(R.string.login_rescan)
            textSizeSp = 11.5f
            radiusDp = 9f
            onClick = { rescanLocal() }
        }, LayoutParams(dp(88f), dp(30f)).apply { topMargin = dp(8f) })
        profileRoot.addView(localHeader, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10f)
        })

        accountHeader = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        profileRoot.addView(accountHeader, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        avatarView = ImageView(host).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                colors = intArrayOf(0xE9EBEE.toInt(), 0xC7CBD1.toInt())
                gradientType = android.graphics.drawable.GradientDrawable.LINEAR_GRADIENT
                setStroke(dp(1f), 0x71A3A7AE)
            }
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: android.view.View, o: android.graphics.Outline) {
                    o.setOval(0, 0, v.width, v.height)
                }
            }
            clipToOutline = true
        }
        Images.into(avatarView, pic(Prefs.avatar, 160), 160)
        accountHeader.addView(avatarView, LayoutParams(dp(52f), dp(52f)))

        val col = LinearLayout(host).apply { orientation = VERTICAL }
        accountHeader.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(12f)
        })

        nickView = TextView(host).apply {
            text = Prefs.nickname.ifEmpty { context.getString(R.string.login_default_nickname) }
            textSize = 16f
            setTextColor(Skin.INK)
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT_BOLD, android.graphics.Typeface.BOLD)
        }
        profileInfo = TextView(host).apply {
            text = context.getString(R.string.login_user_id, Prefs.uid)
            textSize = 11.5f
            setTextColor(Skin.INK_SOFT)
        }
        col.addView(nickView)
        col.addView(profileInfo)

        // 电源图标 = 退出登录，不再写字
        val out = SkeuButton(host).apply {
            icon = Icons.POWER
            iconSizeDp = 16f
            circle = true
            danger = true
            onClick = { logout() }
        }
        accountHeader.addView(out, LayoutParams(dp(38f), dp(38f)))

        playlistTitle = TextView(host).apply {
            text = context.getString(R.string.login_my_playlists)
            textSize = 12f
            setTextColor(Skin.TEXT_TERTIARY)
        }
        profileRoot.addView(playlistTitle, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(14f); bottomMargin = dp(6f)
        })

        playlistAdapter = PlaylistAdapter(host) { pl ->
            if (Prefs.localMode) {
                LocalLibrary.albums().firstOrNull { it.id == pl.id }?.let { host.showAlbumLocal(it) }
            } else if (pl.daily) {
                openDaily()
            } else {
                openPlaylist(pl)
            }
        }
        profileList = ListView(host)
        styleList(host, profileList)
        profileList.adapter = playlistAdapter
        val card = CardHost(host, 12f)
        card.addView(profileList, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        card.addView(playlistSkeleton, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        profileRoot.addView(card, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        addView(profileRoot, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun buildDetailArea() {
        detailRoot = LinearLayout(host).apply {
            orientation = VERTICAL
            setPadding(dp(14f), dp(10f), dp(14f), dp(8f))
        }
        detailTitle = TextView(host).apply {
            textSize = 14f
            setTextColor(Skin.INK)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT_BOLD, android.graphics.Typeface.BOLD)
        }
        // 标题 + 整单下载：歌单动辄几十上百首，逐行点不现实
        val titleRow = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(
            detailTitle,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        val dlAll = SkeuButton(host).apply {
            text = context.getString(R.string.login_download)
            textSizeSp = 11.5f
            radiusDp = 9f
            onClick = {
                val data = detailAdapter.data
                if (data.isEmpty()) {
                    toast(context.getString(R.string.login_no_downloadable_songs))
                } else if (com.skeuo.music.util.Download.needsPermission()) {
                    host.requestStorageFor(data)
                    toast(context.getString(R.string.login_storage_permission_needed))
                } else {
                    val n = com.skeuo.music.util.Download.enqueue(data)
                    toast(
                        if (n > 0) context.getString(R.string.login_added_to_download_queue, n)
                        else context.getString(R.string.login_all_already_downloaded)
                    )
                }
            }
        }
        titleRow.addView(dlAll, LinearLayout.LayoutParams(dp(52f), dp(28f)).apply {
            marginStart = dp(8f)
        })
        detailRoot.addView(titleRow, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(6f)
        })

        detailAdapter = SongAdapter(host) { song, data ->
            val idx = data.indexOfFirst { it.id == song.id }
            Player.start(host, data, if (idx >= 0) idx else 0)
            host.showAnimated(0)
        }
        detailList = ListView(host)
        styleList(host, detailList)
        detailList.adapter = detailAdapter
        val card = CardHost(host, 12f)
        card.addView(detailList, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        card.addView(detailSkeleton, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        detailRoot.addView(card, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        addView(detailRoot, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    /* ---------------- 状态切换 ---------------- */

    private fun rebuild() {
        // 纯本地模式：三态互斥。不进在线分支，就不会出现「登录表单 + 本地专辑」
        // 或「我的歌单 + 本地专辑」两套内容叠加，也不会触发任何联网。
        if (Prefs.localMode) {
            handler.removeCallbacksAndMessages(null)
            inDetail = false
            swap(loginScroll, false)
            swap(profileRoot, true)
            swap(detailRoot, false)
            accountHeader.visibility = GONE
            localHeader.visibility = VISIBLE
            playlistTitle.text = context.getString(R.string.login_albums_by_year)
            refreshLocalHeader()
            // submit() 是整体替换而不是追加，页面单例切回来也不会累加，无需先清空
            playlistAdapter.submit(LocalLibrary.playlists())
            detailAdapter.submit(emptyList())
            updateNav()
            return
        }
        accountHeader.visibility = VISIBLE
        localHeader.visibility = GONE
        playlistTitle.text = context.getString(R.string.login_my_playlists)
        val logged = Prefs.logged
        swap(loginScroll, !logged)
        swap(profileRoot, logged && !inDetail)
        swap(detailRoot, logged && inDetail)

        if (logged) {
            // 头像 / 昵称在登录成功后才拿到，每次刷新都要重新绑定
            nickView.text = Prefs.nickname.ifEmpty { context.getString(R.string.login_default_nickname) }
            profileInfo.text = context.getString(R.string.login_user_id, Prefs.uid)
            Images.into(avatarView, pic(Prefs.avatar, 160), 160)
            Likes.ensure()
            loadPlaylists()
        } else {
            inDetail = false
        }
        updateNav()
    }

    /** 开关翻转 / 扫描完成：按当前模式重画「我的」页，幂等 */
    fun refreshForMode() {
        playlistAdapter.submit(emptyList())
        detailAdapter.submit(emptyList())
        rebuild()
    }

    private fun refreshLocalHeader() {
        val (albums, songs) = LocalLibrary.count()
        localState.text = if (albums == 0) context.getString(R.string.login_no_songs_hint)
        else context.getString(R.string.login_local_stats, albums, songs)
    }

    private fun rescanLocal() {
        val raw = Prefs.localRootUri
        if (raw.isEmpty()) {
            toast(context.getString(R.string.login_select_folder_first))
            return
        }
        toast(context.getString(R.string.login_scanning))
        LocalLibrary.scan(host, android.net.Uri.parse(raw)) { n, err ->
            if (n >= 0) toast(context.getString(R.string.login_local_songs_added, n))
            else toast(
                context.getString(
                    R.string.login_scan_failed,
                    err ?: context.getString(R.string.login_unknown_reason)
                )
            )
            refreshLocalHeader()
            playlistAdapter.submit(LocalLibrary.playlists())
        }
    }

    /**
     * 三个区域（登录 / 歌单 / 详情）互斥显示。
     *
     * 只在"真的从隐藏变可见"时播一次短淡入 —— 登录成功、进出歌单详情都是整屏换内容，
     * 硬切会让画面闪一下。重复调用 rebuild() 刷新数据时不动画，否则每次都会闪。
     */
    private fun swap(v: android.view.View, on: Boolean) {
        val was = v.visibility == android.view.View.VISIBLE
        if (on) {
            v.visibility = android.view.View.VISIBLE
            if (!was) {
                v.animate().cancel()
                v.alpha = 0f
                v.translationY = dp(7f).toFloat()
                v.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(Motion.BASE)
                    .setInterpolator(Motion.STANDARD)
                    .start()
            }
        } else {
            v.visibility = android.view.View.GONE
            v.animate().cancel()
            v.translationY = 0f
            v.alpha = 1f
        }
    }

    private fun logout() {
        handler.removeCallbacksAndMessages(null)
        unikey = ""
        polls = 0
        qrGen++
        Prefs.logout()
        // 表单只是被隐藏，不清空的话退出后 Cookie/密码还留在屏幕上
        cookieInput?.setText(null)
        phoneInput?.setText(null)
        pwdInput?.setText(null)
        Likes.reset()
        playlists = emptyList()
        dailySongs = emptyList()
        dailyDate = ""
        inDetail = false
        detailDaily = false
        playlistAdapter.submit(emptyList())
        detailAdapter.submit(emptyList())
        rebuild()
        host.refreshNav()
        toast(context.getString(R.string.login_logged_out))
    }

    /* ---------------- 歌单 ---------------- */

    private fun loadPlaylists(force: Boolean = false) {
        val uid = Prefs.uid
        if (uid <= 0) return
        if (loadingPlaylists) return
        if (!force && playlists.isNotEmpty()) return
        loadingPlaylists = true
        if (playlists.isEmpty()) playlistSkeleton.show()
        Tasks.then(
            work = { Api.userPlaylists(uid) },
            ok = { list ->
                loadingPlaylists = false
                playlistSkeleton.hide()
                playlists = list
                submitPlaylists()
                if (list.isEmpty()) profileInfo.text = context.getString(R.string.login_user_id_no_playlists, uid)
                loadDaily()
            },
            fail = {
                loadingPlaylists = false
                playlistSkeleton.hide()
                profileInfo.text = context.getString(R.string.login_user_id_playlists_load_failed, uid)
            }
        )
    }

    /** 歌单列表：每日推荐永远置顶，后面才是账号歌单 */
    private fun submitPlaylists() {
        if (!Prefs.logged) {
            playlistAdapter.submit(emptyList())
            return
        }
        val head = Playlist(
            id = 0L, name = context.getString(R.string.login_daily_recommend), cover = "",
            count = dailySongs.size, daily = true
        )
        playlistAdapter.submit(listOf(head) + playlists)
    }

    /** 进页面就先备好当日推荐：置顶位能显示首数，点进去也不用等 */
    private fun loadDaily(force: Boolean = false) {
        if (!Prefs.logged) return
        if (loadingDaily) return
        if (!force && dailySongs.isNotEmpty()) return
        loadingDaily = true
        Tasks.then(
            work = { Api.recommendSongs() },
            ok = { list ->
                loadingDaily = false
                dailySongs = list
                dailyDate = today()
                submitPlaylists()
                if (detailDaily && detailAdapter.data.isEmpty()) {
                    detailAdapter.submit(list)
                    showDaily(list)
                }
            },
            fail = { loadingDaily = false }
        )
    }

    /** 每日推荐详情页：直接看当天网易推了什么歌 */
    private fun openDaily() {
        inDetail = true
        detailDaily = true
        detailPlaylistId = 0L
        detailTitle.text = context.getString(R.string.login_daily_recommend)
        detailAdapter.highlight = Player.current()?.id ?: -1L
        loginScroll.visibility = GONE
        profileRoot.visibility = GONE
        detailRoot.visibility = VISIBLE
        updateNav()
        if (dailySongs.isNotEmpty()) {
            detailAdapter.submit(dailySongs)
            showDaily(dailySongs)
        } else {
            detailAdapter.submit(emptyList())
            detailSkeleton.show()
            detailTitle.text = context.getString(R.string.login_daily_loading)
            Tasks.then(
                work = { Api.recommendSongs() },
                ok = { list ->
                    if (!detailDaily) return@then
                    detailSkeleton.hide()
                    dailySongs = list
                    dailyDate = today()
                    detailAdapter.submit(list)
                    showDaily(list)
                    submitPlaylists()
                },
                fail = { e ->
                    if (!detailDaily) return@then
                    detailSkeleton.hide()
                    detailTitle.text = context.getString(R.string.login_daily_load_failed)
                    toast(context.getString(R.string.login_daily_load_failed_toast, e.message))
                }
            )
        }
    }

    private fun showDaily(list: List<Song>) {
        detailTitle.text = if (list.isEmpty()) context.getString(R.string.login_daily_empty)
        else context.getString(R.string.login_daily_count, list.size)
    }

    private fun openPlaylist(pl: Playlist) {
        inDetail = true
        detailDaily = false
        detailPlaylistId = pl.id
        detailTitle.text = pl.name
        detailAdapter.submit(emptyList())
        detailAdapter.highlight = Player.current()?.id ?: -1L
        loginScroll.visibility = GONE
        profileRoot.visibility = GONE
        detailRoot.visibility = VISIBLE
        updateNav()
        detailSkeleton.show()

        Tasks.then(
            work = {
                Api.playlistDetail(pl.id) { loaded, total ->
                    // 超过 1000 首时逐批补齐：标题实时显示进度，避免大歌单长时间无反馈
                    if (loaded < total) handler.post {
                        if (inDetail && !detailDaily && detailPlaylistId == pl.id) {
                            detailTitle.text = context.getString(
                                R.string.login_playlist_loading_progress, pl.name, loaded, total
                            )
                        }
                    }
                }
            },
            ok = { pair ->
                if (detailPlaylistId != pl.id) return@then
                detailSkeleton.hide()
                detailAdapter.submit(pair.first)
                detailTitle.text = if (pair.first.isEmpty())
                    context.getString(R.string.login_playlist_empty, pl.name)
                else context.getString(R.string.login_playlist_song_count, pl.name, pair.first.size)
            },
            fail = {
                detailSkeleton.hide()
                toast(context.getString(R.string.login_playlist_load_failed, it.message))
            }
        )
    }

    private fun closeDetail() {
        inDetail = false
        detailDaily = false
        detailPlaylistId = 0L
        detailRoot.visibility = GONE
        profileRoot.visibility = VISIBLE
        updateNav()
    }

    /* ---------------- 登录方式 ---------------- */

    private fun buildLogin(root: LinearLayout) {
        // 顶部三段切换：同一屏只展开一种登录方式
        val modeRow = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun modeButton(label: String, desc: String, mode: Int): SkeuButton =
            SkeuButton(host).apply {
                text = label
                textSizeSp = 12.5f
                radiusDp = 10f
                contentDescription = desc
                onClick = { switchMode(mode) }
            }
        val bQr = modeButton(
            context.getString(R.string.login_mode_qr),
            context.getString(R.string.login_mode_qr_desc),
            0
        )
        val bPhone = modeButton(
            context.getString(R.string.login_mode_phone),
            context.getString(R.string.login_phone_login_title),
            1
        )
        val bCookie = modeButton(
            context.getString(R.string.login_mode_cookie),
            context.getString(R.string.login_cookie_login_desc),
            2
        )
        modeQrBtn = bQr
        modePhoneBtn = bPhone
        modeCookieBtn = bCookie
        // 44dp 高，接近 48dp 触控基线；三段仍能在一行放下
        modeRow.addView(bQr, LayoutParams(0, dp(44f), 1f))
        modeRow.addView(bPhone, LayoutParams(0, dp(44f), 1f).apply { marginStart = dp(6f) })
        modeRow.addView(bCookie, LayoutParams(0, dp(44f), 1f).apply { marginStart = dp(6f) })
        root.addView(modeRow, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44f)).apply { bottomMargin = dp(10f) })

        val intro = TextView(host).apply {
            text = context.getString(R.string.login_intro)
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Skin.TEXT_TERTIARY)
        }
        root.addView(intro, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10f) })

        // --- 扫码 ---
        val qrWrap = LinearLayout(host).apply { orientation = VERTICAL }
        qrPanel = qrWrap
        root.addView(qrWrap, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val card = LinearLayout(host).apply {
            orientation = VERTICAL
            background = Skin.card(host, 14f)
            setPadding(dp(14f), dp(14f), dp(14f), dp(12f))
        }
        qrWrap.addView(card, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12f) })

        val cap = TextView(host).apply {
            text = context.getString(R.string.login_qr_caption)
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Skin.INK)
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT_BOLD, android.graphics.Typeface.BOLD)
        }
        card.addView(cap, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val img = ImageView(host).apply {
            contentDescription = context.getString(R.string.login_qr_image_desc)
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(10f).toFloat()
                setColor(0xFFFFFFF9.toInt())
                setStroke(dp(1f), 0x1F8A8F97)
            }
            setPadding(dp(6f), dp(6f), dp(6f), dp(6f))
        }
        qrImage = img
        val holder = FrameLayout(host).apply { setPadding(0, dp(8f), 0, dp(8f)) }
        holder.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(180f)))
        card.addView(holder, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val st = TextView(host).apply {
            text = context.getString(R.string.login_qr_generating)
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTextColor(Skin.TEXT_TERTIARY)
        }
        qrStatus = st
        card.addView(st, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6f) })

        // 圆形刷新键，居中放在二维码下方
        val refreshRow = LinearLayout(host).apply { gravity = Gravity.CENTER }
        val refresh = SkeuButton(host).apply {
            icon = Icons.REFRESH
            iconSizeDp = 18f
            circle = true
            onClick = { newQr() }
        }
        refreshRow.addView(refresh, LayoutParams(dp(44f), dp(44f)))
        card.addView(refreshRow, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44f)).apply { topMargin = dp(10f) })

        // --- 手机号 / 密码 ---
        val phoneWrap = LinearLayout(host).apply { orientation = VERTICAL }
        phonePanel = phoneWrap
        root.addView(phoneWrap, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        sectionTitle(phoneWrap, context.getString(R.string.login_phone_login_title))
        val ph = field(context.getString(R.string.login_phone_hint))
        phoneInput = ph
        phoneWrap.addView(ph, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8f) })
        val pw = field(context.getString(R.string.login_password_hint), true)
        pwdInput = pw
        phoneWrap.addView(pw, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8f) })

        val goPhone = SkeuButton(host).apply {
            icon = Icons.ARROW_RIGHT
            iconSizeDp = 20f
            radiusDp = 14f
            primary = true
            onClick = { loginByPhone() }
        }
        phoneWrap.addView(goPhone, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46f)))

        // --- Cookie ---
        val cookieWrap = LinearLayout(host).apply { orientation = VERTICAL }
        cookiePanel = cookieWrap
        root.addView(cookieWrap, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        sectionTitle(cookieWrap, context.getString(R.string.login_cookie_section_title))
        val ck = field(context.getString(R.string.login_cookie_hint), false, 3)
        cookieInput = ck
        cookieWrap.addView(ck, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8f) })
        val goCookie = SkeuButton(host).apply {
            icon = Icons.CHECK
            radiusDp = 12f
            iconSizeDp = 18f
            onClick = {
                val raw = ck.text.toString().trim()
                if (raw.isEmpty()) toast(context.getString(R.string.login_paste_cookie_first)) else loginByCookie(raw)
            }
        }
        cookieWrap.addView(goCookie, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44f)))

        updateModeUi()
    }

    private fun updateModeUi() {
        qrPanel?.visibility = if (loginMode == 0) VISIBLE else GONE
        phonePanel?.visibility = if (loginMode == 1) VISIBLE else GONE
        cookiePanel?.visibility = if (loginMode == 2) VISIBLE else GONE
        modeQrBtn?.apply { primary = loginMode == 0; invalidate() }
        modePhoneBtn?.apply { primary = loginMode == 1; invalidate() }
        modeCookieBtn?.apply { primary = loginMode == 2; invalidate() }
    }

    private fun switchMode(mode: Int) {
        if (mode !in 0..2 || mode == loginMode) return
        val prev = loginMode
        loginMode = mode
        updateModeUi()
        if (prev == 0) {
            // 切走扫码：停止轮询，避免隐藏的二维码继续请求状态
            handler.removeCallbacksAndMessages(null)
        }
        if (mode == 0 && visible) {
            handler.removeCallbacksAndMessages(null)
            if (unikey.isEmpty()) newQr() else poll(400)
        }
    }

    private fun sectionTitle(root: LinearLayout, text: String) {
        root.addView(TextView(host).apply {
            this.text = text
            textSize = 12f
            setTextColor(Skin.TEXT_TERTIARY)
            gravity = Gravity.CENTER
        }, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10f); bottomMargin = dp(8f)
        })
    }

    private fun field(hint: String, password: Boolean = false, lines: Int = 1): EditText =
        EditText(host).apply {
            background = Skin.groove(host, 12f)
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            textSize = 14f
            setTextColor(Skin.INK)
            setHintTextColor(0x666A6E76.toInt())
            this.hint = hint
            if (password) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            if (lines > 1) { isSingleLine = false; setLines(lines) } else isSingleLine = true
        }

    /* ---------------- 扫码流程 ---------------- */

    private fun newQr() {
        polls = 0
        unikey = ""
        val gen = ++qrGen
        qrImage?.setImageDrawable(null)
        qrStatus?.text = context.getString(R.string.login_qr_generating)
        Tasks.then(
            work = { Api.qrKey() },
            ok = { key ->
                if (gen != qrGen) return@then
                if (key.isEmpty()) {
                    qrStatus?.text = context.getString(R.string.login_qr_fetch_failed_retry)
                    return@then
                }
                unikey = key
                val url = "https://music.163.com/login?codekey=$key"
                Tasks.then(
                    work = { renderQr(url) },
                    ok = { bmp ->
                        if (gen != qrGen) return@then
                        qrImage?.setImageBitmap(bmp)
                        qrStatus?.text = context.getString(R.string.login_qr_scan_hint)
                        poll(1200)
                    },
                    fail = { if (gen == qrGen) qrStatus?.text = context.getString(R.string.login_qr_render_failed) }
                )
            },
            fail = { e ->
                if (gen == qrGen) qrStatus?.text = context.getString(R.string.login_qr_fetch_failed, e.message)
            }
        )
    }

    private fun poll(delay: Long) {
        handler.removeCallbacksAndMessages(null)
        if (!visible || loginMode != 0) return
        val key = unikey
        val gen = qrGen
        handler.postDelayed(object : Runnable {
            override fun run() {
                // 退出/换码后旧轮询必须失效，否则 803 会把用户重新登回去
                if (gen != qrGen || unikey != key || unikey.isEmpty() || loginMode != 0) return
                if (polls++ > 100) {
                    qrStatus?.text = context.getString(R.string.login_qr_expired_refresh)
                    return
                }
                Tasks.then(
                    work = { Api.qrStatus(key) },
                    ok = { code ->
                        if (gen != qrGen || unikey != key) return@then
                        when (code) {
                            803 -> finishLogin()
                            802 -> { qrStatus?.text = context.getString(R.string.login_qr_scanned_confirm); poll(1200) }
                            801 -> { qrStatus?.text = context.getString(R.string.login_qr_confirm_in_app); poll(1500) }
                            800 -> { qrStatus?.text = context.getString(R.string.login_qr_expired_tap_refresh) }
                            else -> poll(1500)
                        }
                    },
                    fail = { if (gen == qrGen && polls < 100) poll(1800) }
                )
            }
        }, delay)
    }

    /* ---------------- 其他方式 ---------------- */

    private fun loginByPhone() {
        val phone = phoneInput?.text?.toString()?.trim() ?: ""
        val pwd = pwdInput?.text?.toString() ?: ""
        if (phone.isEmpty() || pwd.isEmpty()) {
            toast(context.getString(R.string.login_fill_phone_password))
            return
        }
        toast(context.getString(R.string.login_logging_in))
        Tasks.then(
            work = {
                Api.loginCellphone(phone, pwd)
                Prefs.logged
            },
            ok = { finishLogin() },
            fail = { e -> toast(context.getString(R.string.login_login_failed, e.message)) }
        )
    }

    private fun loginByCookie(raw: String) {
        Tasks.then(
            work = {
                Prefs.cookie = raw.replace("\n", " ").trim()
                Api.profile() != null
            },
            ok = { ok0 -> if (ok0) finishLogin() else { Prefs.logout(); toast(context.getString(R.string.login_cookie_invalid)) } },
            // 验证请求失败 ≠ Cookie 无效：保留刚粘贴的凭据，等网络恢复后用户可以再点一次
            fail = { e ->
                toast(
                    context.getString(
                        R.string.login_cookie_verify_failed,
                        e.message ?: context.getString(R.string.login_network_error)
                    )
                )
            }
        )
    }

    private fun finishLogin() {
        Tasks.then(
            work = { Api.profile() },
            ok = { triple ->
                // 服务端明确没有登录态（不是网络失败）：别报“登录成功”
                if (triple == null) {
                    toast(context.getString(R.string.login_login_not_effective))
                    return@then
                }
                // 登录已成功：停止二维码轮询，避免 803 再次触发 finishLogin
                handler.removeCallbacksAndMessages(null)
                unikey = ""
                polls = 0
                qrGen++
                Prefs.saveSession(Prefs.cookie, triple.first, triple.second, triple.third)
                // 会员状态决定能不能下载，登录成功顺手查一次
                com.skeuo.music.util.Tasks.then(
                    work = { com.skeuo.music.api.Api.vipType(triple.first) },
                    ok = { if (it >= 0) Prefs.vipType = it },
                    fail = { }
                )
                handler.post {
                    Likes.reset()
                    playlists = emptyList()
                    // 换了账号：上一账号的推荐必须丢掉，否则会看到别人的歌单
                    dailySongs = emptyList()
                    dailyDate = ""
                    inDetail = false
                    detailDaily = false
                    rebuild()
                    host.refreshNav()
                    toast(context.getString(R.string.login_login_success))
                }
            },
            fail = { handler.post { rebuild(); host.refreshNav() } }
        )
    }

    private fun renderQr(content: String): Bitmap {
        val m = Qr.encode(content, Qr.Level.L)
        val quiet = 4
        val total = m.size + quiet * 2
        val scale = maxOf(2, 320 / total)
        val px = total * scale
        val pixels = IntArray(px * px)
        Arrays.fill(pixels, 0xFFFFFBF0.toInt())
        val ink = 0xFF1A1208.toInt()
        for (y in 0 until m.size) {
            for (x in 0 until m.size) {
                if (!m[x, y]) continue
                val bx = (x + quiet) * scale
                val by = (y + quiet) * scale
                for (dy in 0 until scale) {
                    val row = (by + dy) * px
                    for (dx in 0 until scale) pixels[row + bx + dx] = ink
                }
            }
        }
        return Bitmap.createBitmap(pixels, px, px, Bitmap.Config.ARGB_8888)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacksAndMessages(null)
        super.onDetachedFromWindow()
    }

    override fun onBack(): Boolean {
        // 纯本地模式没有「歌单详情」这一层，返回键交回 Activity
        if (Prefs.localMode) return false
        if (Prefs.logged && inDetail) {
            closeDetail()
            return true
        }
        return false
    }

    override fun onShow() {
        visible = true
        // 本地模式整体短路：不 Likes.ensure、不拉账号歌单、不拉每日推荐、
        // 也不 newQr() 生成二维码（原先未登录时这里会静默联网）
        if (Prefs.localMode) {
            rebuild()
            return
        }
        updateNav()
        if (Prefs.logged) {
            Likes.ensure()
            loadPlaylists(force = playlists.isEmpty())
            // 换个自然日回来要拿新一批推荐：缓存按天失效
            loadDaily(force = dailyDate != today())
            return
        }
        // 手机号 / Cookie 模式下不生成也不轮询二维码
        if (loginMode != 0) return
        if (unikey.isNotEmpty()) poll(400) else newQr()
    }

    override fun onHide() {
        visible = false
        handler.removeCallbacksAndMessages(null)
    }
}
