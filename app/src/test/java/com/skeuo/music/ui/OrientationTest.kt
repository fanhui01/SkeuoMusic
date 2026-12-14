package com.skeuo.music.ui

import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 横屏 / 平板适配。
 *
 * 唱机页竖屏是「唱盘 / LCD / 控制条 / 歌词」自上而下堆叠；横屏必须改成
 * 「左唱盘 + 右（LCD / 歌词）」，控制条横跨底部。否则唱盘按屏宽算直径会把
 * 整屏高度吃掉，歌词区被压成一条缝。
 *
 * 另一个重点是**重排必须可重复**：切换方向时 Activity 不重建（manifest 里声明了
 * configChanges），靠 onConfigChanged 重新挂容器。如果容器内的子 View 也跟着重建，
 * addView 会因为「已有 parent」直接抛异常把 App 打崩。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h800dp-xhdpi")
class OrientationTest {

    @Test
    fun portraitStacksVertically() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val root = act.page(0) as ViewGroup
        assertTrue(
            "竖屏首个子 View 应该是唱盘容器（FrameLayout），不是横向分栏",
            root.getChildAt(0) is FrameLayout
        )
    }

    @Test
    @Config(qualifiers = "w800dp-h400dp-land-xhdpi")
    fun landscapeSplitsIntoTwoColumns() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val root = act.page(0) as ViewGroup
        val top = root.getChildAt(0)
        assertTrue("横屏首个子 View 应是横向分栏容器", top is LinearLayout)
        assertEquals(
            "横屏必须是左右两栏",
            LinearLayout.HORIZONTAL,
            (top as LinearLayout).orientation
        )
        assertEquals("横屏必须是左右两栏", 2, top.childCount)
        // 左栏 = 唱盘 + 控制条；右栏 = LCD + 歌词。两栏都伸到页面底，
        // 控制条不再横跨整屏（横跨会浪费右半边，歌词下面一大块空）
        val left = top.getChildAt(0)
        val right = top.getChildAt(1)
        assertTrue("左栏应是竖排容器（唱盘 + 控制条）", left is LinearLayout)
        assertEquals(LinearLayout.VERTICAL, (left as LinearLayout).orientation)
        assertTrue("右栏应是竖排容器（LCD + 歌词）", right is LinearLayout)
        assertEquals(LinearLayout.VERTICAL, (right as LinearLayout).orientation)
        assertTrue("左栏第一个应是唱盘容器", left.getChildAt(0) is FrameLayout)
        assertTrue("左栏第二个应是控制条（内含拨轮）", (left.getChildAt(1) as ViewGroup).childCount > 0)
        assertTrue("右栏第一个应是 LCD", right.getChildAt(0) is LcdView)
        assertTrue("右栏第二个应是歌词纸面", right.getChildAt(1) is FrameLayout)
        // 右栏不再有独立的页面级子 View 挂在下面（旧版横屏把控制条加在 page 上）
        assertTrue("控制条应在左栏里，不应挂在页面根部", root.childCount == 2)
    }

    /**
     * 横屏唱盘要**相对规格条居中**：唱盘圆心与银色凹槽的中心线对齐。
     *
     * 控制条从行首排（拨轮占 66dp），按容器居中会让唱盘看起来偏右——
     * 这是用户对着横屏截图指出来的。
     */
    @Test
    @Config(qualifiers = "w800dp-h400dp-land-xhdpi")
    fun landscapePlatterCentersOnSpecPlate() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val page = layout(act, 1600, 700)
        val left = (page.getChildAt(0) as LinearLayout).getChildAt(0) as ViewGroup
        val deck = left.getChildAt(0) as ViewGroup
        val strip = left.getChildAt(1) as ViewGroup
        val plate = (0 until strip.childCount).map { strip.getChildAt(it) }
            .first { it.width > 120 * act.resources.displayMetrics.density }
        val tt = findTurntable(page)!!
        val platterCx = deck.left + tt.left + tt.width / 2f
        val plateCx = strip.left + plate.left + plate.width / 2f
        assertTrue(
            "唱盘圆心应与规格条中心线对齐（唱盘 $platterCx vs 规格条 $plateCx）",
            kotlin.math.abs(platterCx - plateCx) <= 2f
        )
    }

    /** 横屏右栏（LCD + 歌词）的底边要和左栏（唱盘 + 控制条）的底边对齐 */
    @Test
    @Config(qualifiers = "w800dp-h400dp-land-xhdpi")
    fun landscapeColumnsShareBottomEdge() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val page = layout(act, 1600, 700)
        val row = page.getChildAt(0) as ViewGroup
        val left = row.getChildAt(0)
        val right = row.getChildAt(1)
        assertEquals(
            "左右两栏底边应齐平（左 ${left.bottom} vs 右 ${right.bottom}）",
            left.bottom, right.bottom
        )
        val lcd = (right as ViewGroup).getChildAt(0)
        val paper = right.getChildAt(1)
        assertEquals("歌词纸面应伸到右栏底部", right.bottom - right.paddingBottom, paper.bottom)
        assertTrue("歌词高度应大于 LCD（有空就扩给歌词）", paper.height > lcd.height)
    }

    /** 竖屏 LCD 留在唱盘下面那一整行，不能跑进控制条 */
    @Test
    fun portraitLcdStaysAboveStrip() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val root = act.page(0) as ViewGroup
        val strip = (0 until root.childCount).map { root.getChildAt(it) }
            .firstOrNull { it is ViewGroup && (0 until it.childCount).any { c -> it.getChildAt(c) is QualityWheel } }
        assertNotNull("应能找到控制条", strip)
        val inStrip = (0 until (strip as ViewGroup).childCount)
            .any { strip.getChildAt(it) is LcdView }
        assertTrue("竖屏 LCD 不应挤进控制条", !inStrip)
        assertTrue("竖屏 LCD 应挂在页面上", (0 until root.childCount).any { root.getChildAt(it) is LcdView })
    }

    /** 连续重排不能崩（「子 View 已有 parent」的经典现场） */
    @Test
    fun rebuildIsIdempotent() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val root = act.page(0) as ViewGroup
        val page = root as SkeuoPage
        val before = root.childCount
        repeat(3) { page.onConfigChanged() }
        assertEquals("反复重排后子 View 数量应保持一致", before, root.childCount)
    }

    /** 平板竖屏：能正常构造且仍是上下堆叠（横向空间由 limitContentWidth 限宽处理） */
    @Test
    @Config(qualifiers = "w800dp-h1280dp-port-xhdpi")
    fun tabletPortraitBuildsNormally() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val root = act.page(0) as ViewGroup
        assertTrue("平板竖屏仍是上下堆叠", root.getChildAt(0) is FrameLayout)
    }

    /** 横屏下反复重排同样不能崩 */
    @Test
    @Config(qualifiers = "w800dp-h400dp-land-xhdpi")
    fun landscapeRebuildIsIdempotent() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val root = act.page(0) as ViewGroup
        val page = root as SkeuoPage
        repeat(3) { page.onConfigChanged() }
        val top = root.getChildAt(0)
        assertTrue(top is LinearLayout)
        assertEquals(LinearLayout.HORIZONTAL, (top as LinearLayout).orientation)
        assertEquals(2, top.childCount)
    }

    private fun findTurntable(v: android.view.View): TurntableView? {
        if (v is TurntableView) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) findTurntable(v.getChildAt(i))?.let { return it }
        }
        return null
    }

    private fun layout(act: MainActivity, wPx: Int, hPx: Int): ViewGroup {
        val page = act.page(0) as ViewGroup
        val sw = android.view.View.MeasureSpec.makeMeasureSpec(wPx, android.view.View.MeasureSpec.EXACTLY)
        val sh = android.view.View.MeasureSpec.makeMeasureSpec(hPx, android.view.View.MeasureSpec.EXACTLY)
        // fitDeck 的 requestLayout 是 post 出去的：跑完主线程队列再布局一次才拿到真值
        page.measure(sw, sh); page.layout(0, 0, wPx, hPx)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        page.measure(sw, sh); page.layout(0, 0, wPx, hPx)
        return page
    }

    /** 横屏唱盘必须吃满左栏的短边：v5.4 里它只占中间一小块，四周全是空地 */
    @Test
    @Config(qualifiers = "w800dp-h400dp-land-xhdpi")
    fun landscapeDeckFillsColumn() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val page = layout(act, 1600, 700)
        // 左栏（row 的第 0 个子 View）里的第 0 个才是唱盘容器
        val left = (page.getChildAt(0) as LinearLayout).getChildAt(0) as ViewGroup
        val deck = left.getChildAt(0)
        val tt = findTurntable(page)!!
        val shortSide = minOf(deck.width, deck.height)
        assertTrue("唱盘尺寸应有意义: ${tt.width}", tt.width > 0)
        assertTrue(
            "唱盘应吃满左栏短边（实测 ${tt.width} vs 短边 $shortSide）",
            tt.width >= shortSide * 0.9f
        )
    }

    /**
     * 角标（红心 / 金标）必须落在**盘面之外**，且不能超出容器。
     *
     * 反例是 v5.6：它把角标按唱盘方框的角摆，唱盘放大后红心和金标正压在
     * 唱片（甚至唱臂）上。角标是面板零件，不该盖住盘面。
     */
    @Test
    @Config(qualifiers = "w800dp-h400dp-land-xhdpi")
    fun badgesStayOffThePlatter() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val page = layout(act, 1600, 700)
        // 左栏（row 的第 0 个子 View）里的第 0 个是唱盘容器
        val deck = ((page.getChildAt(0) as LinearLayout).getChildAt(0) as ViewGroup).getChildAt(0) as ViewGroup
        val tt = findTurntable(page)!!
        val cx = tt.left + tt.width / 2f
        val cy = tt.top + tt.height / 2f
        val rad = minOf(tt.width, tt.height) / 2f
        var checked = 0
        for (i in 0 until deck.childCount) {
            val v = deck.getChildAt(i)
            if (v === tt || v.visibility != android.view.View.VISIBLE) continue
            // 1) 必须完整落在容器里（不能被裁掉）
            assertTrue("角标不能超出容器左边界", v.left >= 0)
            assertTrue("角标不能超出容器上边界", v.top >= 0)
            assertTrue("角标不能超出容器右边界", v.right <= deck.width)
            assertTrue("角标不能超出容器下边界", v.bottom <= deck.height)
            // 2) 角标中心必须在盘面之外：否则就是盖在唱片上
            val dx = (v.left + v.width / 2f) - cx
            val dy = (v.top + v.height / 2f) - cy
            val dist = kotlin.math.sqrt(dx * dx + dy * dy)
            assertTrue(
                "角标中心不该压在盘面上（距圆心 $dist < 半径 $rad）",
                dist >= rad * 0.95f
            )
            checked++
        }
        assertTrue("至少应有一个可见角标被检查", checked > 0)
    }

    /**
     * 红心回到 v5.5 的位置：唱盘区**左上角**，横竖屏都居左。
     *
     * v5.6/5.7 把它当"角标"沿盘面对角线推到盘外，用户要的是原来那颗
     * 贴在面板左上角的零件，所以这里不再让 DeckFrame 挪它。
     */
    @Test
    fun heartSitsTopStartInPortrait() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertHeartTopStart(act, layout(act, 720, 1600))
    }

    @Test
    @Config(qualifiers = "w800dp-h400dp-land-xhdpi")
    fun heartSitsTopStartInLandscape() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertHeartTopStart(act, layout(act, 1600, 700))
    }

    private fun assertHeartTopStart(act: MainActivity, page: ViewGroup) {
        val holder = findHeartHolder(page)
        assertNotNull("页面里应有红心", holder)
        val d = act.resources.displayMetrics.density
        val heart = (0 until holder!!.childCount).map { holder.getChildAt(it) }
            .first { it is HeartButton }
        assertTrue(
            "红心应贴着唱盘区左上角（实测 left=${heart.left / d}dp）",
            heart.left / d <= 16f
        )
        assertTrue(
            "红心应贴着唱盘区左上角（实测 top=${heart.top / d}dp）",
            heart.top / d <= 16f
        )
    }

    private fun findHeartHolder(v: android.view.View): ViewGroup? {
        if (v is HeartButton) return null
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i)
                if (c is HeartButton) return v
                findHeartHolder(c)?.let { return it }
            }
        }
        return null
    }

    /** 横屏规格条（那条银色凹槽）不能被 weight 拉成满屏长条 */
    @Test
    @Config(qualifiers = "w800dp-h400dp-land-xhdpi")
    fun landscapeSpecPlateIsNotStretched() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val page = layout(act, 1600, 700)
        // 控制条在左栏里（唱盘下方）
        val strip = ((page.getChildAt(0) as LinearLayout).getChildAt(0) as ViewGroup).getChildAt(1) as ViewGroup
        // 规格条 = 控制条里唯一带凹槽背景、且宽度明显大于拨轮的子 View
        val plate = (0 until strip.childCount).map { strip.getChildAt(it) }
            .firstOrNull { it.width > 0 && it.width > 120 * act.resources.displayMetrics.density }
        assertNotNull("应能找到规格条", plate)
        val wDp = plate!!.width / act.resources.displayMetrics.density
        assertTrue(
            "横屏规格条应吃剩余宽度而不是撑满（实测 ${wDp}dp，控制条宽 ${strip.width}px）",
            wDp <= 260f
        )
    }

    /** 640dp 窄横屏：左栏放不下“拨轮 + 定宽 196dp + 两圆键”，不能把 USB 键裁出屏幕 */
    @Test
    @Config(qualifiers = "w640dp-h360dp-land-xhdpi")
    fun landscapeNarrowStripKeepsButtonsVisible() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val page = layout(act, 1280, 720)
        val left = (page.getChildAt(0) as LinearLayout).getChildAt(0) as ViewGroup
        val strip = left.getChildAt(1) as ViewGroup
        val d = act.resources.displayMetrics.density
        assertTrue("控制条高度必须容纳 62dp 拨轮（实测 ${strip.height / d}dp）", strip.height / d >= 62f)
        val last = strip.getChildAt(strip.childCount - 1)
        assertTrue(
            "最右侧 USB 键不能被裁出控制条（right=${last.right}px, strip=${strip.width}px）",
            last.width > 0 && last.right <= strip.width
        )
        val plate = (0 until strip.childCount).map { strip.getChildAt(it) }
            .firstOrNull { it.width > 0 && it.width > 100 * d }
        assertNotNull("窄横屏也应保留规格条", plate)
        assertTrue("规格条必须给两个圆键留出空间", plate!!.right < last.left)
    }
}
