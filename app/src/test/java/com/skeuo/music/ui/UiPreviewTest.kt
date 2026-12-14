package com.skeuo.music.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import com.skeuo.music.api.Comment
import com.skeuo.music.api.Playlist
import com.skeuo.music.api.Song
import com.skeuo.music.player.Player
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Config
import java.io.File

/**
 * 把每个页面在 JVM 上绘制成 PNG，用于人工检查拟物 UI 效果。
 * 输出到 /tmp/skeuo-preview/ui/，仅测试期使用。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h640dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)

class UiPreviewTest {

    /** 在视图树里找第一个指定类型的控件（给预览注入假数据用） */
    private fun <T : android.view.View> find(root: android.view.View, cls: Class<T>): T? {
        if (cls.isInstance(root)) return cls.cast(root)
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                find(root.getChildAt(i), cls)?.let { return it }
            }
        }
        return null
    }

    private fun sample() = listOf(
        Song(186855L, "晴天", "周杰伦", "叶惠美", "", 269000),
        Song(185809L, "稻香", "周杰伦", "魔杰座", "", 223000),
        Song(1330348068L, "起风了", "买辣椒也用券", "起风了", "", 325000),
        Song(28815250L, "夜曲", "周杰伦", "十一月的萧邦", "", 226000)
    )

    /** 预览用：伪造一条 Hi-Res 流，让规格牌/LCD 编码标签显示真实排版 */
    private fun fakeFormat(page: android.view.View) {
        try {
            Player::class.java.getDeclaredField("stream").apply {
                isAccessible = true
                set(Player, com.skeuo.music.api.Api.Stream("https://example.invalid/a.flac", "flac", 999000))
            }
            page.javaClass.getDeclaredField("audioInfo").apply {
                isAccessible = true
                set(page, com.skeuo.music.util.AudioInfo.Info(96_000, 24, 2, "FLAC"))
            }
            page.javaClass.getDeclaredMethod("renderStrip").apply {
                isAccessible = true
                invoke(page)
            }
            // 预览 Hi-Res 档位：拨轮指到 HI-RES，金标亮起
            com.skeuo.music.util.Prefs.quality = 3
            page.javaClass.getDeclaredField("wheel").apply {
                isAccessible = true
                (get(page) as QualityWheel).index = 3
            }
            page.javaClass.getDeclaredMethod("refreshBadge").apply {
                isAccessible = true
                invoke(page)
            }
        } catch (t: Throwable) {
            println("fakeFormat failed: $t")
        }
    }

    private fun render(index: Int, name: String, prepare: (MainActivity) -> Unit = {}) {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        act.show(index)
        prepare(act)
        val page = act.page(index)
        val w = 1080
        val h = 1920 - 300 // 去掉导航条与 tab 的高度，模拟内容区
        page.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY)
        )
        page.layout(0, 0, w, h)
        // 列表首屏淡入 / 标题上浮都是属性动画：这里把动画帧推完，
        // 否则截图会停在 alpha=0 的第一帧，整块列表看起来是空的
        repeat(16) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper(
                16, java.util.concurrent.TimeUnit.MILLISECONDS
            )
            page.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY)
            )
            page.layout(0, 0, w, h)
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        // 多画几帧让歌词动画收敛：前几帧画到草稿位图上，最后一帧才落到成品
        val scratch = Canvas(Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888))
        repeat(5) {
            scratch.drawColor(0xFFC9CACD.toInt())
            page.draw(scratch)
        }
        canvas.drawColor(0xFFC9CACD.toInt())
        page.draw(canvas)
        val dir = File("/tmp/skeuo-preview/ui").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 92, it) }
    }

    @Before
    fun flatMode() {
        UiFlags.flat = true
    }

    @Test
    fun renderAll() {
        render(0, "1_唱机") { act ->
            Player.setQueue(sample())
            fakeFormat(act.page(0))
            find(act.page(0), LyricsView::class.java)?.apply {
                lines = com.skeuo.music.util.Lrc.parse(
                    "[00:00.00]晴天 - 周杰伦\n[00:01.00]故事的小黄花\n" +
                        "[00:06.00]从出生那年就飘着 童年的荡秋千随记忆一直晃到现在 吹着前奏望着天空我想起花瓣试着掉落\n" +
                        "[00:16.00]为你翘课的那一天 花落的那一天 教室的那一间 我怎么看不见\n" +
                        "[00:24.00]消失的下雨天 我好想再淋一遍"
                )
                timeProvider = { 12000L }
            }
        }
        render(1, "2_搜索") { act ->
            find(act.page(1), android.widget.ListView::class.java)?.adapter =
                SongAdapter(act) { _, _ -> }.apply { submit(sample()) }
        }
        render(2, "3_评论") { act ->
            Player.setQueue(sample())
            find(act.page(2), android.widget.ListView::class.java)?.adapter =
                CommentAdapter(act).apply {
                    submit(
                        listOf(
                            Comment(1, "可乐加冰", "", "前奏一响，整个夏天就回来了。", 1759831200000, 1280),
                            Comment(2, "阿树", "", "这首歌听了十年，还是会起鸡皮疙瘩。", 1759744800000, 486),
                            Comment(3, "小满", "", "叶惠美这张专辑真的是神作，首首经典。", 1759658400000, 233)
                        )
                    )
                }
        }
        render(4, "15_专辑") { act ->
            val p = act.page(4)
            val cls = p.javaClass
            cls.getDeclaredField("name").apply {
                isAccessible = true
                (get(p) as android.widget.TextView).text = "起风了"
            }
            cls.getDeclaredField("info").apply {
                isAccessible = true
                (get(p) as android.widget.TextView).text = "买辣椒也用券 · 3 首"
            }
            val ad = cls.getDeclaredField("adapter").apply { isAccessible = true }.get(p) as SongAdapter
            ad.submit(sample().take(4))
        }
        render(3, "4_登录")
        // 滚动到底部，验证手机号 / Cookie 登录区可达
        render(3, "5_登录底部") { act ->
            act.page(3).post { }
            (act.page(3) as? android.view.ViewGroup)?.let { vg ->
                val sc = vg.getChildAt(0) as? android.widget.ScrollView
                sc?.scrollTo(0, 100000)
            }
        }
    }

    private fun renderFrame(name: String) {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        act.show(0)
        Player.setQueue(sample())
        fakeFormat(act.page(0))
        find(act.page(0), LyricsView::class.java)?.apply {
            lines = com.skeuo.music.util.Lrc.parse(
                "[00:00.00]晴天 - 周杰伦\n[00:02.00]故事的小黄花\n" +
                    "[00:07.00]从出生那年就飘着 童年的荡秋千 随记忆一直晃到现在\n" +
                    "[00:14.00]吹着前奏望着天空 我想起花瓣试着掉落\n" +
                    "[00:21.00]为你翘课的那一天 花落的那一天 教室的那一间\n" +
                    "[00:28.00]消失的下雨天 我好想再淋一遍"
            )
            timeProvider = { 15_500L }
        }
        val dm = act.resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        val decor = act.window.decorView
        decor.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY)
        )
        decor.layout(0, 0, w, h)
        // 让进场 / 标题淡入等短动画跑到终态，截图才是稳定后的画面
        org.robolectric.shadows.ShadowLooper.idleMainLooper(1, java.util.concurrent.TimeUnit.SECONDS)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        decor.draw(Canvas(bmp))
        File("/tmp/skeuo-preview/ui", "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 92, it) }
    }

    @Test
    @Config(sdk = [33], qualifiers = "w320dp-h640dp-xhdpi")
    fun frameNarrow() = renderFrame("10_整机_320dp")

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h800dp-xhdpi")
    fun frameSmall() = renderFrame("7_整机_360dp")

    @Test
    @Config(sdk = [33], qualifiers = "w412dp-h915dp-xxhdpi")
    fun frameNormal() = renderFrame("8_整机_412dp")

    @Test
    @Config(sdk = [33], qualifiers = "w430dp-h932dp-xxhdpi")
    fun frameLarge() = renderFrame("9_整机_430dp")

    @Test
    fun renderWholeFrame() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        act.show(0)
        val decor = act.window.decorView
        val w = 1080
        val h = 1920
        decor.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY)
        )
        decor.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        decor.draw(Canvas(bmp))
        File("/tmp/skeuo-preview/ui", "6_整机.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 92, it) }
    }

    @Test
    fun renderProfile() {
        // 伪造登录态，只用于界面预览
        com.skeuo.music.util.Prefs.cookie = "MUSIC_U=preview; __csrf=preview"
        com.skeuo.music.util.Prefs.uid = 32953014L
        com.skeuo.music.util.Prefs.nickname = "周杰伦的乐迷"
        com.skeuo.music.util.Prefs.avatar = ""
        render(3, "11_我的") { act ->
            val lv = find(act.page(3), android.widget.ListView::class.java)
            (lv?.adapter as? PlaylistAdapter)?.submit(
                listOf(
                    Playlist(0L, "每日推荐", "", 20, 0, "", daily = true),
                    Playlist(24381616L, "我喜欢的音乐", "", 1267, 5),
                    Playlist(13053354982L, "2024 年度歌单", "", 9, 20),
                    Playlist(12529334864L, "深夜写代码", "", 36, 0),
                    Playlist(7174700283L, "2021 年度歌单", "", 10, 20)
                )
            )
        }
        com.skeuo.music.util.Prefs.logout()
    }

    /** 每日推荐详情页：验证推荐理由（红字）与列表排版和官方 App 一致 */
    @Test
    fun renderDaily() {
        com.skeuo.music.util.Prefs.cookie = "MUSIC_U=preview; __csrf=preview"
        com.skeuo.music.util.Prefs.uid = 32953014L
        com.skeuo.music.util.Prefs.nickname = "周杰伦的乐迷"
        com.skeuo.music.util.Prefs.avatar = ""
        render(3, "20_每日推荐") { act ->
            val p = act.page(3)
            val songs = listOf(
                Song(1L, "鼓楼", "赵雷", "无法长大", "", 252000, reason = "超 76% 人播放"),
                Song(2L, "Let It Out", "陈奕迅", "…3mm", "", 214000, reason = "十万红心"),
                Song(3L, "在日落前拥抱", "尓东/戈桑玛", "你我", "", 231000, reason = "超清母带"),
                Song(4L, "爱情小孩", "张国荣", "爱情小孩", "", 268000, reason = "昨日上方播放"),
                Song(5L, "双", "连麻Swimming", "新鸭线", "", 187000, reason = "关注的人新歌"),
                // 服务端对没有理由的歌返回 JSON null，这里复现一下：不该出现 "null" 字样
                Song(6L, "岛人ぬ宝", "BEGIN", "ビギンの一五一会", "", 355000, reason = "null"),
                Song(7L, "正解 (混声三部合唱)", "RADWIMPS", "正解", "", 358000, reason = "")
            )
            p.javaClass.getDeclaredField("dailySongs").apply {
                isAccessible = true
                set(p, songs)
            }
            p.javaClass.getDeclaredMethod("openDaily").apply {
                isAccessible = true
                invoke(p)
            }
        }
        com.skeuo.music.util.Prefs.logout()
    }

    /** 整机渲染某个页面（含标题条），用来看 NavBar 上的键位与页面是否重复 */
    private fun renderDecor(index: Int, name: String, prepare: (MainActivity) -> Unit = {}) {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        act.show(index)
        prepare(act)
        val dm = act.resources.displayMetrics
        val w = dm.widthPixels
        val h = dm.heightPixels
        val decor = act.window.decorView
        decor.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY)
        )
        decor.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        decor.draw(Canvas(bmp))
        File("/tmp/skeuo-preview/ui", "$name.png").outputStream()
            .use { bmp.compress(Bitmap.CompressFormat.PNG, 92, it) }
    }

    @Test
    fun renderSettingsFrame() {
        // 注入一份"源 96k/24bit → 输出 96k/24bit"的规格，让状态卡的「重采样」行有内容可看
        val info = com.skeuo.music.util.AudioInfo.Info(96_000, 24, 2, "FLAC")
        com.skeuo.music.player.Player.sourceInfo = info
        runCatching {
            com.skeuo.music.player.Player::class.java
                .getDeclaredField("outputInfo")
                .apply { isAccessible = true }
                .set(com.skeuo.music.player.Player, info)
        }
        renderDecor(5, "21_设置") { act ->
            // 放到 show 之后再注入并重刷一次：onShow 里已经刷过一轮，这里补上规格
            com.skeuo.music.player.Player.sourceInfo = info
            val page = act.page(5)
            page.javaClass.getDeclaredMethod("refreshStatus")
                .apply { isAccessible = true }
                .invoke(page)
        }
        com.skeuo.music.player.Player.sourceInfo = null
    }

    @Test
    fun renderProfileFrame() {
        com.skeuo.music.util.Prefs.cookie = "MUSIC_U=preview; __csrf=preview"
        com.skeuo.music.util.Prefs.uid = 32953014L
        com.skeuo.music.util.Prefs.nickname = "周杰伦的乐迷"
        com.skeuo.music.util.Prefs.avatar = ""
        renderDecor(3, "22_我的整机") { act ->
            val lv = find(act.page(3), android.widget.ListView::class.java)
            (lv?.adapter as? PlaylistAdapter)?.submit(
                listOf(
                    Playlist(0L, "每日推荐", "", 20, 0, "", daily = true),
                    Playlist(24381616L, "我喜欢的音乐", "", 1267, 5),
                    Playlist(12529334864L, "深夜写代码", "", 36, 0)
                )
            )
        }
        com.skeuo.music.util.Prefs.logout()
    }

    @Test
    fun renderCommentRows() {        val ctx = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val list = android.widget.LinearLayout(ctx).apply { orientation = android.widget.LinearLayout.VERTICAL }
        repeat(3) { i ->
            list.addView(CommentRow(ctx).apply {
                bind(
                    Comment(
                        i.toLong(), "听众$i", "", "这首前奏一响，整个夏天就回来了。听得人心里发烫。",
                        System.currentTimeMillis() - i * 3600_000L, 1280 - i
                    )
                )
            })
        }
        val w = 1080
        val h = 360
        list.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.AT_MOST)
        )
        list.layout(0, 0, w, list.measuredHeight)
        val bmp = Bitmap.createBitmap(w, list.measuredHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(0xFFC9CACD.toInt())
        list.draw(canvas)
        val dir = File("/tmp/skeuo-preview/ui").apply { mkdirs() }
        File(dir, "5_评论行.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 92, it) }
    }

    /** 骨架屏单独出图：真实加载态要发网络请求，这里直接渲染组件 */
    @Test
    fun renderSkeletonRows() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val v = SkeletonView(ctx)
        v.rows = 6
        v.show()
        v.alpha = 1f
        val w = 1000
        val h = 6 * ctx.resources.displayMetrics.density.toInt() * 59 + 40
        v.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY)
        )
        v.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(0xFFF7F8FA.toInt())
        v.draw(c)
        File("/tmp/skeuo-preview/ui", "23_骨架屏.png").outputStream()
            .use { bmp.compress(Bitmap.CompressFormat.PNG, 92, it) }
    }
}
