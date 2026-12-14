package com.skeuo.music.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import com.skeuo.music.player.Player
import com.skeuo.music.util.Prefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 视觉回归矩阵（Robolectric）：按 docs/DESIGN-5.7.md 的断点 × 主题出图，
 * 只做结构与边界断言，不做像素对比，避免后续布局改动悄悄破坏适配。
 *
 * 输出：/tmp/skeuo-preview/matrix/（仅测试期使用，供人工核查）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VisualMatrixTest {

    private var oldTheme = 1
    private var oldFollow = false
    private var oldAccent = -1
    private var oldNotifAsked = false
    private var oldFlat = false
    private var oldCookie = ""
    private var oldUid = 0L
    private var oldNick = ""
    private var oldAvatar = ""
    private var oldVip = 0
    private var oldLocalMode = false
    private var oldLocalRoot = ""

    @Before
    fun saveGlobals() {
        oldTheme = Prefs.theme
        oldFollow = Prefs.themeFollowSystem
        oldAccent = Prefs.accent
        oldNotifAsked = Prefs.notifAsked
        oldFlat = UiFlags.flat
        oldCookie = Prefs.cookie
        oldUid = Prefs.uid
        oldNick = Prefs.nickname
        oldAvatar = Prefs.avatar
        oldVip = Prefs.vipType
        oldLocalMode = Prefs.localMode
        oldLocalRoot = Prefs.localRootUri
        // 与其它预览测试一致：Robolectric 软件渲染器不支持 Shader，预览用纯色替代渐变/平铺
        UiFlags.flat = true
    }

    @After
    fun restoreGlobals() {
        Prefs.theme = oldTheme
        Prefs.themeFollowSystem = oldFollow
        Prefs.accent = oldAccent
        Prefs.notifAsked = oldNotifAsked
        Prefs.cookie = oldCookie
        Prefs.uid = oldUid
        Prefs.nickname = oldNick
        Prefs.avatar = oldAvatar
        Prefs.vipType = oldVip
        Prefs.localMode = oldLocalMode
        Prefs.localRootUri = oldLocalRoot
        UiFlags.flat = oldFlat
        Skin.onSystemNightChanged(false)
        Skin.resetCache()
    }

    /** 精确测量并布局页面；把动画帧推完后再量一次，让结构断言看到稳定布局 */
    private fun layoutPage(page: View, w: Int, h: Int) {
        val ws = View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY)
        val hs = View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
        page.measure(ws, hs)
        page.layout(0, 0, w, h)
        repeat(16) {
            ShadowLooper.idleMainLooper(16, TimeUnit.MILLISECONDS)
            page.measure(ws, hs)
            page.layout(0, 0, w, h)
        }
    }

    /** 递归收集所有 VISIBLE 子 View 中 right/bottom 落在页面外（允许 1px 误差）的项 */
    private fun visibleOverflow(page: View, allowPx: Int = 1): List<String> {
        var checked = 0
        val overflow = ArrayList<String>()
        fun walk(v: View, originX: Int, originY: Int) {
            if (v.visibility != View.VISIBLE) return
            val left = originX + v.left
            val top = originY + v.top
            if (v !== page) {
                checked++
                val right = originX + v.right
                val bottom = originY + v.bottom
                if (right > page.width + allowPx || bottom > page.height + allowPx) {
                    overflow += "${v.javaClass.simpleName}[right=$right,bottom=$bottom]"
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), left, top)
            }
        }
        walk(page, 0, 0)
        assertTrue("应至少检查一个可见子 View", checked > 0)
        return overflow
    }

    /** 递归检查所有 VISIBLE 子 View 的 right/bottom 是否落在页面内（允许 1px 误差） */
    private fun assertVisibleChildrenInside(page: View, allowPx: Int = 1) {
        val overflow = visibleOverflow(page, allowPx)
        assertTrue(
            "可见子 View 超出页面 ${page.width}x${page.height}（允许 ${allowPx}px）: " +
                overflow.joinToString(", "),
            overflow.isEmpty()
        )
    }

    /** 子 View 左边缘在页面坐标系中的 x（page 为根，沿 parent 链累加 left） */
    private fun leftInPage(page: View, child: View): Int {
        var x = 0
        var cur: View? = child
        while (cur != null && cur !== page) {
            x += cur.left
            cur = cur.parent as? View
        }
        return x
    }

    private fun writePng(page: View, name: String): File {
        val w = page.width
        val h = page.height
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val scratch = Canvas(Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888))
        // 多画几帧让淡入/滚动等短动画收敛；截图仅供人工核查，不参与断言
        repeat(5) {
            scratch.drawColor(Skin.PAPER)
            page.draw(scratch)
        }
        val canvas = Canvas(bmp)
        canvas.drawColor(Skin.PAPER)
        page.draw(canvas)
        val dir = File("/tmp/skeuo-preview/matrix").apply { mkdirs() }
        val out = File(dir, name)
        out.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 92, it) }
        return out
    }

    /** Compact 320dp × 480dp（xhdpi → 640×960）：唱机页不得把任何可见子 View 顶出页面 */
    @Test
    @Config(qualifiers = "w320dp-h480dp-xhdpi")
    fun playerRendersAtCompact320() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        act.show(0)
        val page = act.page(0)
        layoutPage(page, 640, 960)

        val root = page as ViewGroup
        assertTrue("320dp 唱机页应有子 View", root.childCount > 0)
        assertEquals("页面宽度应为 640px", 640, page.width)
        assertEquals("页面高度应为 960px", 960, page.height)
        assertVisibleChildrenInside(page)

        val shot = writePng(page, "player_320.png")
        assertTrue("截图未写出: ${shot.absolutePath}", shot.exists() && shot.length() > 0)
    }

    /** Normal 360dp × 800dp 深色主题：验证深色档真的作用到页面构建与绘制 */
    @Test
    @Config(qualifiers = "w360dp-h800dp-mdpi")
    fun playerRendersInDarkTheme() {
        Prefs.themeFollowSystem = false
        Skin.setTheme(Skin.THEME_DARK)

        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val page = act.page(0)
        layoutPage(page, 360, 800)

        assertTrue("创建 Activity 后 Skin.dark 应保持为 true", Skin.dark)
        val root = page as ViewGroup
        assertTrue("深色唱机页应有子 View", root.childCount > 0)
        assertEquals("页面宽度应为 360px", 360, page.width)
        assertEquals("页面高度应为 800px", 800, page.height)

        val shot = writePng(page, "player_dark.png")
        assertTrue("截图未写出: ${shot.absolutePath}", shot.exists() && shot.length() > 0)
    }

    /** Normal 360dp × 800dp 深色主题设置页：通过 show(5) 进入并验证可见与结构 */
    @Test
    @Config(qualifiers = "w360dp-h800dp-mdpi")
    fun settingsRendersInDarkTheme() {
        Prefs.themeFollowSystem = false
        Skin.setTheme(Skin.THEME_DARK)

        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        act.show(5)
        val page = act.page(5)
        layoutPage(page, 360, 800)

        assertTrue("深色主题应保持生效", Skin.dark)
        assertTrue("page(5) 应为设置页", page is SettingsPage)
        assertEquals("设置页应可见", View.VISIBLE, page.visibility)
        val root = page as ViewGroup
        assertTrue("设置页应有子 View", root.childCount > 0)
        assertEquals("页面宽度应为 360px", 360, page.width)
        assertEquals("页面高度应为 800px", 800, page.height)

        val shot = writePng(page, "settings_dark.png")
        assertTrue("截图未写出: ${shot.absolutePath}", shot.exists() && shot.length() > 0)
    }

    /** Tablet 800dp × 1280dp（xhdpi → 1600×2560）：连续 show(0) 与布局不得抛异常 */
    @Test
    @Config(qualifiers = "w800dp-h1280dp-xhdpi")
    fun orientationRebuildDoesNotCrashOnTablet() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val dm = act.resources.displayMetrics
        assertEquals("平板 qualifier 宽度应为 1600px", 1600, dm.widthPixels)
        assertEquals("平板 qualifier 高度应为 2560px", 2560, dm.heightPixels)
        val page = act.page(0)
        val w = dm.widthPixels
        val h = dm.heightPixels

        // 连续两轮 show(0) + 测量/布局：重复重排若抛异常（如子 View 已有 parent）用例直接失败
        act.show(0)
        layoutPage(page, w, h)
        act.show(0)
        layoutPage(page, w, h)

        val root = page as ViewGroup
        assertTrue("平板唱机页应有子 View", root.childCount > 0)
        assertTrue("平板竖屏首个子 View 应是唱盘容器", root.getChildAt(0) is FrameLayout)
        assertEquals("平板页面宽度应为 1600px", 1600, page.width)
        assertEquals("平板页面高度应为 2560px", 2560, page.height)

        val shot = writePng(page, "player_tablet.png")
        assertTrue("截图未写出: ${shot.absolutePath}", shot.exists() && shot.length() > 0)
    }

    /** Normal 360dp × 800dp 深色主题搜索页：page(1) 结构完整、可绘制 */
    @Test
    @Config(qualifiers = "w360dp-h800dp-mdpi")
    fun searchRendersInDarkTheme() {
        Prefs.themeFollowSystem = false
        Prefs.localMode = false
        Skin.setTheme(Skin.THEME_DARK)

        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        act.show(1)
        val page = act.page(1)
        layoutPage(page, 360, 800)

        assertTrue("创建 Activity 后 Skin.dark 应保持为 true", Skin.dark)
        assertTrue("page(1) 应为搜索页", page is SearchPage)
        assertEquals("搜索页应可见", View.VISIBLE, page.visibility)
        val root = page as ViewGroup
        assertTrue("深色搜索页应有子 View", root.childCount > 0)
        assertEquals("页面宽度应为 360px", 360, page.width)
        assertEquals("页面高度应为 800px", 800, page.height)

        val shot = writePng(page, "search_dark.png")
        assertTrue("截图未写出: ${shot.absolutePath}", shot.exists() && shot.length() > 0)
    }

    /** Normal 360dp × 800dp 深色主题评论页：无当前歌曲时显示提示，不触发评论请求 */
    @Test
    @Config(qualifiers = "w360dp-h800dp-mdpi")
    fun commentsRendersInDarkTheme() {
        Prefs.themeFollowSystem = false
        Prefs.localMode = false
        // 清掉可能从前一个用例遗留的当前曲：CommentsPage.onShow 有歌时会自动拉评论（联网）
        Player.stop(RuntimeEnvironment.getApplication())
        Skin.setTheme(Skin.THEME_DARK)

        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        act.show(2)
        val page = act.page(2)
        layoutPage(page, 360, 800)

        assertTrue("创建 Activity 后 Skin.dark 应保持为 true", Skin.dark)
        assertTrue("page(2) 应为评论页", page is CommentsPage)
        assertEquals("评论页应可见", View.VISIBLE, page.visibility)
        val root = page as ViewGroup
        assertTrue("深色评论页应有子 View", root.childCount > 0)
        assertEquals("页面宽度应为 360px", 360, page.width)
        assertEquals("页面高度应为 800px", 800, page.height)

        val shot = writePng(page, "comments_dark.png")
        assertTrue("截图未写出: ${shot.absolutePath}", shot.exists() && shot.length() > 0)
    }

    /**
     * Compact 320dp × 480dp（xhdpi → 640×960）专辑页：不调用 open(id)（会发 Api.album 请求），
     * 直接 show(4) 渲染空态布局；越界只打印 WARN，同时断言标题列仍保有宽度且在页内。
     */
    @Test
    @Config(qualifiers = "w320dp-h480dp-xhdpi")
    fun albumRendersAtCompact320() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        act.show(4)
        val page = act.page(4)
        layoutPage(page, 640, 960)

        assertTrue("page(4) 应为专辑页", page is AlbumPage)
        assertEquals("专辑页应可见", View.VISIBLE, page.visibility)
        val root = page as ViewGroup
        assertTrue("320dp 专辑页应有子 View", root.childCount > 0)
        assertEquals("页面宽度应为 640px", 640, page.width)
        assertEquals("页面高度应为 960px", 960, page.height)

        val overflow = visibleOverflow(page)
        if (overflow.isNotEmpty()) {
            println("WARN albumRendersAtCompact320 可见子 View 越界: ${overflow.joinToString(", ")}")
        }
        val title = AlbumPage::class.java.getDeclaredField("name")
            .apply { isAccessible = true }.get(page) as TextView
        val titleColumn = title.parent as View
        assertEquals("320dp 专辑标题列应可见", View.VISIBLE, titleColumn.visibility)
        assertTrue("320dp 专辑标题列不应被压成 0 宽: width=${titleColumn.width}", titleColumn.width > 0)
        val titleLeft = leftInPage(page, titleColumn)
        assertTrue(
            "320dp 专辑标题列越出页面: [$titleLeft, ${titleLeft + titleColumn.width}] / ${page.width}",
            titleLeft >= 0 && titleLeft + titleColumn.width <= page.width
        )

        val shot = writePng(page, "album_320.png")
        assertTrue("截图未写出: ${shot.absolutePath}", shot.exists() && shot.length() > 0)
    }

    /** Normal 360dp × 800dp 深色主题未登录「我的」页：登录表单可见、歌单区隐藏 */
    @Test
    @Config(qualifiers = "w360dp-h800dp-mdpi")
    fun loginRendersInDarkTheme() {
        Prefs.themeFollowSystem = false
        Prefs.localMode = false
        Prefs.logout()
        Skin.setTheme(Skin.THEME_DARK)

        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        // 不调用 show(3)：未登录且扫码模式下 LoginPage.onShow() 会自动 newQr() 发起网络请求。
        // LoginPage.init 里的 rebuild() 已按未登录态建好登录表单，直接测量 + 绘制即可，全程离线。
        val page = act.page(3)
        layoutPage(page, 360, 800)

        assertTrue("创建 Activity 后 Skin.dark 应保持为 true", Skin.dark)
        assertFalse("登录页应为未登录态", Prefs.logged)
        assertTrue("page(3) 应为登录页", page is LoginPage)
        val root = page as ViewGroup
        assertTrue("深色登录页应有子 View", root.childCount > 0)
        val loginScroll = root.getChildAt(0)
        assertTrue("未登录态应显示登录表单", loginScroll is ScrollView)
        assertEquals("登录表单应可见", View.VISIBLE, loginScroll.visibility)
        assertEquals("未登录时歌单区应隐藏", View.GONE, root.getChildAt(1).visibility)
        assertEquals("页面宽度应为 360px", 360, page.width)
        assertEquals("页面高度应为 800px", 800, page.height)

        val shot = writePng(page, "login_dark.png")
        assertTrue("截图未写出: ${shot.absolutePath}", shot.exists() && shot.length() > 0)
    }
}
