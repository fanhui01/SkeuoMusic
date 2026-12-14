package com.skeuo.music.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.SparseArray
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.skeuo.music.App
import com.skeuo.music.BuildConfig
import com.skeuo.music.R
import com.skeuo.music.api.Song
import com.skeuo.music.player.Player
import com.skeuo.music.util.BugLog
import com.skeuo.music.util.Download
import com.skeuo.music.util.LocalLibrary
import com.skeuo.music.util.Prefs
import com.skeuo.music.util.dp
import com.skeuo.music.util.toast
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 唯一 Activity：Mac 菜单栏式标题条 + 内容区 + 金属 TabBar。
 * 全面屏适配：edge-to-edge + 动态取状态栏/手势条/刘海/输入法 inset。
 */
class MainActivity : Activity() {

    private lateinit var host: LinearLayout
    private lateinit var nav: NavBarView
    private lateinit var content: FrameLayout
    private lateinit var tab: TabBarView
    private lateinit var bottomPad: View
    private val pages = SparseArray<View>(4)

    private val titles by lazy {
        arrayOf(
            getString(R.string.main_title_player),
            getString(R.string.main_title_search),
            getString(R.string.main_title_comments),
            getString(R.string.main_title_mine),
            getString(R.string.main_title_album),
            getString(R.string.main_title_settings)
        )
    }
    private val albumTitle by lazy { getString(R.string.main_title_album) }   // 专辑页标题，进入后会被专辑名替换
    var current = 0
    private var shownPage: SkeuoPage? = null

    private var insetTop = 0
    private var insetBottom = 0
    private var insetLeft = 0
    private var insetRight = 0
    private var tabHidden = false
    /** 是否处于后台：从后台回来时才重放页面 onShow，避免重复注册 */
    private var stopped = false
    /** 标题条两侧的键位：右上角放动作，左上角统一放返回 */
    private var navRight: Pair<Int, () -> Unit>? = null
    private var navLeft: Pair<Int, () -> Unit>? = null

    /** 仅 debug 版：内置日志面板 */
    private var logPanel: LogPanel? = null

    /** onDestroy 后置 true：已经 post 到主线程队列里的曲库刷新回调据此不再碰 View */
    private var destroyed = false
    /**
     * 本地曲库后台载入完成回调。保存成字段是为了 onDestroy 能用同一引用 remove；
     * 统一 host.post 刷新，只更新已创建的页面（pages.get 为 null 时不创建新页）。
     */
    private val onLibraryLoaded: () -> Unit = {
        if (!destroyed) host.post {
            if (!destroyed) {
                refreshLists(content)
                // 只有本地模式才需要把曲库结果重铺到「我的」/搜索；在线模式刷新
                // 会清空歌单详情状态，反而打断用户正在看的页面。
                if (Prefs.localMode) {
                    (pages.get(3) as? LoginPage)?.refreshForMode()
                    (pages.get(1) as? SearchPage)?.refreshForMode()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(ColorDrawable(if (Skin.aqua) 0xFFC9CACD.toInt() else Skin.PAPER))

        host = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Skin.steelPlate(this@MainActivity)
        }

        nav = NavBarView(this, 0)
        content = PagerFrame(this)
        tab = TabBarView(this) { i -> showAnimated(i) }
        bottomPad = View(this)

        host.addView(nav, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, navBarHeight()))
        host.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        host.addView(tab, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, tabBarHeight()))
        host.addView(bottomPad, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0))

        val shell = FrameLayout(this)
        shell.addView(host, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(shell)
        // 必须在 setContentView 之后：insetsController 依赖已创建的 DecorView
        setupEdgeToEdge()
        registerBackDispatcher()
        applyInsets()
        // 换主题会 recreate：回到原来的页面，而不是把用户丢回唱机页
        val restore = savedInstanceState?.getInt(KEY_PAGE, 0) ?: 0
        show(if (restore in 0..5 && restore != 4) restore else 0)
        if (BuildConfig.DEBUG) attachDebugTools(shell)
        // 通知权限只问一次：每次启动都弹窗会被用户当成骚扰，拒绝后仍可去系统设置开启
        if (Build.VERSION.SDK_INT >= 33 && !Prefs.notifAsked &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            Prefs.notifAsked = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
        }
        // 平板上限制内容宽度，避免横向被拉得过散
        limitContentWidth()
        // 后台建一次已下载索引：列表行的下载键据此显示"对勾"
        Download.refreshIndex { }
        // 每完成一首就让当前页的列表重画：整张下载时不用手动切页也能看到勾
        Download.onChange = { content.post { refreshLists(content) } }
        // 本地曲库在后台载入：完成（或失败）后刷新已创建的「我的」/搜索/列表；
        // 若注册时已经载入完成，addOnLoaded 会立即经主线程触发一次同样的刷新
        LocalLibrary.addOnLoaded(onLibraryLoaded)
        // 主题切换等场景会重建 Activity：新窗口从淡出处接回来，避免整屏"闪白"
        if (savedInstanceState != null) {
            host.alpha = 0f
            host.animate().alpha(1f).setDuration(Motion.BASE).setInterpolator(Motion.STANDARD).start()
        }
    }

    /**
     * debug 版独有：右下角一颗 LOG 小圆键 → 打开排障面板。
     * 正式版不会挂载，也不会产生任何日志开销。
     */
    private fun attachDebugTools(shell: FrameLayout) {
        val panel = LogPanel(this)
        shell.addView(panel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        logPanel = panel

        val btn = TextView(this).apply {
            text = getString(R.string.main_debug_log)
            textSize = 10.5f
            gravity = Gravity.CENTER
            setTextColor(0xFFF2F4F7.toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xC0202A24.toInt())
                setStroke(dp(1f), 0x803FA271.toInt())
            }
            alpha = 0.82f
            setOnClickListener {
                visibility = View.GONE
                panel.open()
            }
        }
        panel.onClose = { btn.visibility = View.VISIBLE }
        // 挂在内容区里（TabBar 之上），show() 切换页面时不能把它一起隐藏
        btn.tag = "skeuo-debug"
        content.addView(btn, FrameLayout.LayoutParams(dp(42f), dp(42f)).apply {
            // 放右下：播放页顶部是进度条，压上去会挡住剩余时间
            gravity = Gravity.BOTTOM or Gravity.END
            rightMargin = dp(12f)
            bottomMargin = dp(84f)
        })
    }

    /** 主动开启 edge-to-edge：内容绘制到状态栏与手势条之下，再用 inset 让开 */
    private fun setupEdgeToEdge() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                window.setDecorFitsSystemWindows(false)
                // Android 15 起 statusBarColor 已失效，真正决定图标明暗的是
                // APPEARANCE_LIGHT_*。深色主题必须清掉，否则深底上画深色图标。
                applyBarAppearance()
            } catch (t: Throwable) {
                // 个别 ROM 的 DecorView 未就绪，忽略即可
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                (if (!Skin.dark) View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR else 0) or
                (if (Build.VERSION.SDK_INT >= 27 && !Skin.dark) View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0)
            @Suppress("DEPRECATION")
            window.statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            window.navigationBarColor =
                // API 26 还不支持深色导航栏图标：用深色底，避免白色图标看不见
                if (Build.VERSION.SDK_INT >= 27) Color.TRANSPARENT else 0xFF1E2124.toInt()
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
    }

    /** 系统栏图标明暗跟随当前皮肤；换主题/昼夜切换后都要重算 */
    private fun applyBarAppearance() {
        if (Build.VERSION.SDK_INT < 30) return
        try {
            val mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            // LIGHT_* = 深色图标，只适合浅色底
            val appearance = if (Skin.dark) 0 else mask
            window.insetsController?.setSystemBarsAppearance(appearance, mask)
        } catch (t: Throwable) {
        }
    }

    private fun applyInsets() {
        host.setOnApplyWindowInsetsListener { _, insets ->
            val top: Int
            val bottomBars: Int
            val ime: Int
            var left = 0
            var right = 0
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                top = bars.top
                bottomBars = bars.bottom
                left = bars.left
                right = bars.right
                ime = insets.getInsets(WindowInsets.Type.ime()).bottom
            } else {
                @Suppress("DEPRECATION")
                top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                bottomBars = insets.systemWindowInsetBottom
                @Suppress("DEPRECATION")
                left = insets.systemWindowInsetLeft
                @Suppress("DEPRECATION")
                right = insets.systemWindowInsetRight
                ime = 0
            }
            var cutT = 0
            var cutL = 0
            var cutR = 0
            if (Build.VERSION.SDK_INT >= 28) {
                insets.displayCutout?.let {
                    cutT = it.safeInsetTop
                    cutL = it.safeInsetLeft
                    cutR = it.safeInsetRight
                }
            }
            val t = max(top, cutT)
            val b = max(bottomBars, ime)
            val l = max(left, cutL)
            val r = max(right, cutR)
            val keyboard = ime > bottomBars
            if (t != insetTop || b != insetBottom || l != insetLeft || r != insetRight ||
                keyboard != tabHidden
            ) {
                insetTop = t
                insetBottom = b
                insetLeft = l
                insetRight = r
                tabHidden = keyboard
                // 横屏刘海/侧边导航也要让开，否则标题条两端的键位会被遮住
                host.setPadding(l, 0, r, 0)
                nav.setInset(t)
                nav.layoutParams = nav.layoutParams.apply { height = navBarHeight() + t }
                tab.visibility = if (keyboard) View.GONE else View.VISIBLE
                bottomPad.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, b)
                nav.requestLayout()
            }
            insets
        }
        host.requestApplyInsets()
    }

    /** 横屏时把上下两条栏压薄，把纵向空间让给内容 */
    private val landscape: Boolean
        get() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private fun navBarHeight(): Int = dp(if (landscape) 40f else 48f)

    private fun tabBarHeight(): Int = dp(if (landscape) 46f else 56f)

    private fun applyBarHeights() {
        nav.layoutParams = nav.layoutParams.apply { height = navBarHeight() + insetTop }
        tab.layoutParams = tab.layoutParams.apply { height = tabBarHeight() }
        nav.requestLayout()
        tab.requestLayout()
    }

    /** 平板（含折叠屏展开态）：最小宽度 >= 600dp */
    private val isTablet: Boolean
        get() = resources.configuration.smallestScreenWidthDp >= 600

    private fun limitContentWidth() {
        val w = resources.configuration.screenWidthDp
        // 横屏时唱机页是左右两栏，需要更多横向空间；平板竖屏也别把内容挤成窄窄一条
        val maxW = when {
            landscape -> 980
            isTablet -> 720
            else -> 560
        }
        val pad = if (w > maxW) dp((w - maxW) / 2f) else 0
        for (v in listOf<View>(nav, content, tab)) {
            v.setPadding(pad, v.paddingTop, pad, v.paddingBottom)
        }
    }

    /**
     * 切页。
     *
     * 这里必须**无条件复位**目标页的 translationX / alpha / scale：横滑拖动会把当前页
     * 整体平移并轻微缩小，若中途改用底部 Tab 切走，旧页只是变 GONE，位移与缩放还留在
     * View 上；下次切回来就会带着那次拖动的偏移显示（列表左边缘被裁掉）。动画也要一并
     * cancel，否则回弹动画会在页面不可见时继续写 translationX / scale。
     */
    fun show(index: Int) {
        current = index
        // 切页时两侧键位都清空，由目标页在 onShow 里重新声明自己需要什么
        navRight = null
        navLeft = null
        val view = page(index)
        val prev = shownPage
        val changed = prev !== view

        for (i in 0 until content.childCount) {
            val c = content.getChildAt(i)
            // debug 版的浮动 LOG 键常驻内容区，不参与页面切换的显隐
            if (c.tag == "skeuo-debug" || c === view) continue
            if (c.visibility != View.GONE) c.visibility = View.GONE
            c.animate().cancel()
            c.translationX = 0f
            c.alpha = 1f
            c.scaleX = 1f
            c.scaleY = 1f
        }
        if (view.parent == null) {
            content.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        // 唯一入口，先归位再决定要不要播进场动画（scale 也不能带回上一次拖动的残余）
        view.animate().cancel()
        view.translationX = 0f
        view.alpha = 1f
        view.scaleX = 1f
        view.scaleY = 1f
        view.visibility = View.VISIBLE
        if (changed) {
            prev?.onHide()
            (view as? SkeuoPage)?.onShow()
            shownPage = (view as? SkeuoPage)
        }
        // 专辑页不属于 Tab，保持「唱片机」高亮；设置页挂在「我的」下
        tab.selected = when (index) {
            4 -> 0
            5 -> 3
            else -> index
        }
        if (index in titles.indices) nav.title = titles[index]
        refreshNav()
    }

    /**
     * 底部 Tab 切页：带一次轻微的方向推入。
     *
     * 方向和页面顺序一致（往后翻就从右侧进来），位移只有 12dp——Tab 切换是"同一层级的
     * 横向邻居"，不该像二级页面那样大滑。重复点当前 Tab 只回弹一下，不做进场。
     */
    fun showAnimated(index: Int) {
        if (index == current && page(index).visibility == View.VISIBLE) {
            Motion.pop(tab)
            return
        }
        val forward = index > current
        show(index)
        val v = page(index)
        v.animate().cancel()
        v.alpha = 0f
        v.translationX = dp(if (forward) 12f else -12f).toFloat()
        // 新页像一张刚被抽出的纸：比静止态略小一点，落位时回正
        v.scaleX = 0.994f
        v.scaleY = 0.994f
        v.animate()
            .alpha(1f)
            .translationX(0f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(Motion.duration(Motion.BASE))
            .setInterpolator(Motion.STANDARD)
            .start()
    }

    fun page(index: Int): View {
        val existing = pages.get(index)
        if (existing != null) return existing
        val created: View = when (index) {
            0 -> PlayerPage(this)
            1 -> SearchPage(this)
            2 -> CommentsPage(this)
            3 -> LoginPage(this)
            5 -> SettingsPage(this)
            else -> AlbumPage(this)
        }
        pages.put(index, created)
        return created
    }

    fun refreshNav() {
        nav.rightIcon = navRight?.first ?: 0
        nav.onRight = navRight?.second
        nav.leftIcon = navLeft?.first ?: 0
        nav.onLeft = navLeft?.second
    }

    /** 打开专辑页（不属于 Tab，用左上角返回箭头回唱片机） */
    fun showAlbum(id: Long) {
        val p = page(4) as AlbumPage
        p.open(id)
        show(4)
        // 二级页面从右侧推入一小段，和"进入下一层"的空间关系一致
        Motion.enter(page(4), 16f, Motion.SLOW)
        nav.title = albumTitle
        setNavBack { show(0) }
    }

    /** 打开本地专辑页（纯本地模式）：数据已在内存曲库里，不联网 */
    fun showAlbumLocal(album: LocalLibrary.Album) {
        val p = page(4) as AlbumPage
        p.openLocal(album)
        show(4)
        Motion.enter(page(4), 16f, Motion.SLOW)
        nav.title = album.name
        setNavBack { show(0) }
    }

    /** 打开 SAF 文件夹选择器，结果在 onActivityResult(REQ_LOCAL_DIR) 里处理 */
    @Suppress("DEPRECATION")
    fun pickLocalFolder() {
        try {
            startActivityForResult(LocalLibrary.pickIntent(), REQ_LOCAL_DIR)
        } catch (t: Throwable) {
            toast(getString(R.string.main_cannot_open_folder_picker))
        }
    }

    /**
     * 开关翻转的统一入口：切模式那一瞬间必须清空队列，
     * 否则会出现「我的」已是本地专辑、唱机还在播上一模式的在线歌。
     */
    fun onLocalModeChanged() {
        Player.clearQueue(this)
        (pages.get(3) as? LoginPage)?.refreshForMode()
        // 搜索页空态随模式切换：本地模式铺全部歌曲，在线模式清掉本地残留
        (pages.get(1) as? SearchPage)?.refreshForMode()
        // 在线专辑页依赖 albumId 联网取数，切到本地后它已经没有上下文，统一回唱机
        if (current == 4) show(0)
        BugLog.log("local", "localMode=${Prefs.localMode} queue cleared")
    }

    /** 递归刷新可见列表：下载状态变了，行内的下载键要跟着从进度环变成对勾 */
    private fun refreshLists(v: View) {
        if (v is android.widget.ListView) {
            try {
                (v.adapter as? android.widget.BaseAdapter)?.notifyDataSetChanged()
            } catch (t: Throwable) {
                // 列表正在布局时通知会抛，下一帧再试一次就够了
            }
            return
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) refreshLists(v.getChildAt(i))
        }
    }

    /**
     * 带过渡地重建（切主题 / 切强调色）。
     *
     * 直接 recreate() 会让整屏闪一下；先让当前内容轻微内缩并淡到 0.82，
     * 新窗口再从 0 淡回 1，形成一次连贯的"换肤"。
     */
    fun recreateWithFade() {
        try {
            host.animate().cancel()
            host.animate()
                .alpha(0.82f)
                .scaleX(0.994f)
                .scaleY(0.994f)
                .setDuration(90L)
                .setInterpolator(Motion.STANDARD)
                .withEndAction { recreate() }
                .start()
        } catch (t: Throwable) {
            recreate()
        }
    }

    fun setNavTitle(t: String) {
        nav.title = t
    }

    /** 页面可临时占用标题条右上角的圆形键 */
    fun setNavAction(icon: Int, action: (() -> Unit)?) {
        navRight = if (icon != 0 && action != null) Pair(icon, action) else null
        refreshNav()
    }

    /** 标题条左上角的返回键（null = 不显示）。二级页面统一走这里 */
    fun setNavBack(action: (() -> Unit)?) {
        navLeft = if (action != null) Pair(Icons.BACK, action) else null
        refreshNav()
    }

    // API 33+ 走 registerBackDispatcher()；这个重写只服务 26~32。
    // Lint 的 GestureBackNavigation 不认这种分层写法，单独豁免。
    @SuppressLint("GestureBackNavigation")
    override fun onBackPressed() {
        if (!handleBack()) super.onBackPressed()
    }

    /**
     * targetSdk 33+ 的返回键走 OnBackInvokedDispatcher，系统不会再调用
     * onBackPressed()。这里把同一套逻辑注册进去，并为 26~32 保留旧入口。
     */
    private fun registerBackDispatcher() {
        if (Build.VERSION.SDK_INT < 33) return
        try {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) {
                if (!handleBack()) finish()
            }
        } catch (t: Throwable) {
            BugLog.log("app", "back dispatcher 注册失败: ${t.message}")
        }
    }

    /** 返回 true = 已消费（面板/二级页/非首页），false = 交给系统退出 */
    private fun handleBack(): Boolean {
        val p = logPanel
        if (p != null && p.isOpen()) {
            p.close()
            return true
        }
        if (shownPage?.onBack() == true) return true
        if (current == 5) {
            show(3)
            return true
        }
        if (current != 0) {
            show(0)
            return true
        }
        return false
    }

    /* ---------------- 下载所需的存储权限 ---------------- */

    private val pendingDownload = ArrayList<Song>()

    /**
     * 下载前的权限闸门。
     *
     * Android 10 起写公共音乐库走 MediaStore，**不需要任何权限**；
     * 只有 8/9 要 WRITE_EXTERNAL_STORAGE。少问一次就少一次拒绝。
     */
    /** 授权后真正入队的是整批：以前只传一首，"下载整张"在 8/9 上会只下一首 */
    fun requestStorageFor(songs: List<Song>) {
        if (songs.isEmpty()) return
        if (Build.VERSION.SDK_INT >= 29) {
            Download.enqueue(songs)
            return
        }
        pendingDownload.clear()
        pendingDownload.addAll(songs)
        requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_STORAGE)
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_STORAGE) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            val list = ArrayList(pendingDownload)
            pendingDownload.clear()
            if (list.isNotEmpty()) Download.enqueue(list)
        } else {
            toast(getString(R.string.main_no_storage_permission))
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_LOCAL_DIR) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null) {
                // SAF 的 tree Uri 必须持久化授权，否则重启后读不到文件夹
                try {
                    contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (t: Throwable) {
                    BugLog.log("local", "persist uri fail: ${t.message}")
                }
                Prefs.localRootUri = uri.toString()
                LocalLibrary.scan(this, uri) { n, err ->
                    if (n >= 0) toast(getString(R.string.main_local_songs_added, n))
                    else toast(getString(R.string.main_scan_failed, err ?: getString(R.string.main_unknown_reason)))
                    (pages.get(3) as? LoginPage)?.refreshForMode()
                    (pages.get(5) as? SettingsPage)?.refreshLocal()
                }
            }
            return
        }
        if (requestCode == BugLog.REQ_SAVE && resultCode == RESULT_OK) {
            val uri = data?.data
            if (uri == null) {
                toast(getString(R.string.main_no_save_location))
                return
            }
            toast(
                getString(
                    if (BugLog.writeTo(this, uri)) R.string.main_log_saved
                    else R.string.main_save_failed
                )
            )
        }
    }

    override fun onStart() {
        super.onStart()
        App.foreground = true
        // 系统夜间模式可能在本进程存活期间切换，图标明暗重新算一次
        applyBarAppearance()
        if (stopped) {
            stopped = false
            // 回到前台：恢复当前页的计时器、监听与唱片旋转
            shownPage?.onShow()
        }
    }

    override fun onStop() {
        App.foreground = false
        stopped = true
        // 退到后台就停掉页面自己的 250ms/1s 计时器：播放交给前台服务，UI 不必空转
        shownPage?.onHide()
        super.onStop()
    }

    override fun onDestroy() {
        // 先摘监听并封死回调：已排进主线程队列的曲库刷新也不能再操作即将销毁的 View
        destroyed = true
        LocalLibrary.removeOnLoaded(onLibraryLoaded)
        if (!stopped) shownPage?.onHide()
        shownPage = null
        pages.clear()
        // 这两个都是进程级单例：不清会把整棵 View 树/Activity 留到进程结束
        Download.onChange = null
        com.skeuo.music.player.UsbDac.cancelPending(this)
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val nightNow = (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val wasDark = Skin.dark
        Skin.onSystemNightChanged(nightNow)
        // 跟随系统时夜间模式真的变了：整页重建，让所有自绘控件换深色令牌
        if (com.skeuo.music.util.Prefs.themeFollowSystem && wasDark != Skin.dark) {
            recreateWithFade()
            return
        }
        host.background = Skin.steelPlate(this)
        limitContentWidth()
        applyBarHeights()
        // 页面自己重排：唱机页横屏要从"上下堆叠"改成"左唱盘 + 右歌词"，控制条挪到底部
        for (i in 0 until pages.size()) {
            (pages.valueAt(i) as? SkeuoPage)?.let { runCatching { it.onConfigChanged() } }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // 专辑页（4）依赖 albumId，重建后没有上下文，统一回到唱机
        outState.putInt(KEY_PAGE, current)
    }

    /** 供页面查询内容区可用高度（歌词/唱片自适应用） */
    fun contentHeightPx(): Int = content.height

    /**
     * 内容区：横向滑动只在「我的」与「设置」之间生效。
     *
     *  · 在「我的」页左滑 → 进设置
     *  · 在设置页右滑 → 回「我的」
     *
     * 其它页面一律不接管：Tab 之间的切换交给底部栏，页面自己的横向手势
     * （唱片切歌、列表横向滚动）也不会被抢。
     */
    private inner class PagerFrame(ctx: Context) : FrameLayout(ctx) {

        private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var tracking = false
        private var swiping = false

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (current != 3 && current != 5) return false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    tracking = true
                    swiping = false
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!tracking) return swiping
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    // 横向意图足够明确才接管，避免和列表的纵向滚动抢事件
                    if (abs(dx) > slop * 2 && abs(dx) > abs(dy) * 1.6f) {
                        // 这个方向没有去处（比如「我的」页往右滑）就完全不接管
                        if (nextPage(dx < 0) < 0) {
                            tracking = false
                            return false
                        }
                        tracking = false
                        swiping = true
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    tracking = false
                    swiping = false
                }
            }
            return false
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (!swiping) return false
            when (e.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    dragTo(e.x - downX)
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val dx = e.x - downX
                    val dy = e.y - downY
                    swiping = false
                    // 极短轻点（未形成拖动距离）按控件点击处理，便于无障碍 performClick 路径
                    if (abs(dx) < slop && abs(dy) < slop) performClick()
                    settle(dx, dy)
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    swiping = false
                    springBack()
                    return true
                }
            }
            return true
        }
    }

    /** 拖动跟手：手指到哪页跟到哪，并按拖动比例轻微收小（最小 0.988） */
    private fun dragTo(dx: Float) {
        val v = page(current)
        v.translationX = (dx * 0.55f).coerceIn(-content.width * 0.6f, content.width * 0.6f)
        // 归一化到 translationX 的 clamp 边界：拖到最远时正好缩到 0.988，形成"纸页被推走"的层次
        val k = min(1f, abs(dx) / (content.width.coerceAtLeast(1) * 0.6f))
        val s = 1f - 0.012f * k
        v.scaleX = s
        v.scaleY = s
    }

    /** 松手：够远就翻页，否则弹回原位 */
    private fun settle(dx: Float, dy: Float) {
        val forward = dx < 0
        val target = nextPage(forward)
        val pass = target >= 0 && abs(dx) > content.width * 0.16f && abs(dx) > abs(dy) * 1.2f
        if (!pass) {
            springBack()
            return
        }
        flipTo(target, forward)
    }

    private fun springBack() {
        // 位移和缩放一起回正：松手未达翻页阈值时不能留下拖动缩小的残影
        page(current).animate()
            .translationX(0f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(Motion.duration(Motion.FAST))
            .setInterpolator(Motion.SETTLE)
            .start()
    }

    /**
     * 翻页：旧页立即让位，新页从手指离开的那一侧推入。
     * 现场只有新页参与动画——旧页已经 GONE，再做滑出既看不见也白白多一帧。
     */
    private fun flipTo(target: Int, forward: Boolean) {
        show(target)
        val v = page(target)
        val from = (if (forward) 1f else -1f) * content.width * 0.40f
        v.animate().cancel()
        v.translationX = from
        v.alpha = 0.45f
        // 翻页时新页从略小的纸面展开，和横向推入一起落位
        v.scaleX = 0.992f
        v.scaleY = 0.992f
        v.animate()
            .translationX(0f)
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(Motion.duration(Motion.BASE))
            .setInterpolator(Motion.DECELERATE)
            .start()
    }

    /** 左滑 = 前进；目前只有「我的 ↔ 设置」这一级，其它页返回 -1 表示不接管 */
    private fun nextPage(forward: Boolean): Int = when (current) {
        3 -> if (forward) 5 else -1      // 我的 → 设置（左滑）
        5 -> if (forward) -1 else 3      // 设置 → 我的（右滑）
        else -> -1
    }

    private companion object {
        const val REQ_STORAGE = 8
        const val REQ_LOCAL_DIR = 9
        const val KEY_PAGE = "skeuo_page"
    }
}
