package com.skeuo.music.ui

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** v1.4 回归：唱针轻点不再卡住擦洗状态、导航栏不再显示账号名 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h800dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RegressionTest {

    private var scrubStarts = 0
    private var scrubEnds = 0
    private var taps = 0

    private fun turntable(): TurntableView {
        val ctx = RuntimeEnvironment.getApplication()
        return TurntableView(ctx).apply {
            maxSizeDp = 240f
            listener = object : TurntableView.Listener {
                override fun onScrubStart() { scrubStarts++ }
                override fun onScrubTo(ms: Long) { }
                override fun onScrubEnd(ms: Long) { scrubEnds++ }
                override fun onTap() { taps++ }
                override fun onSwitch(dir: Int) { }
            }
            positionProvider = { 30_000L }
            durationMs = 120_000L
        }.also {
            it.measure(
                View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY)
            )
            it.layout(0, 0, 720, 720)
        }
    }

    /** 从控件自己的 armGeometry() 取唱臂中点，几何再调也不会误伤测试 */
    private fun armMid(tv: TurntableView): FloatArray {
        val m = TurntableView::class.java.getDeclaredMethod("armGeometry")
        m.isAccessible = true
        val g = m.invoke(tv) as FloatArray
        return floatArrayOf((g[0] + g[2]) / 2f, (g[1] + g[3]) / 2f)
    }

    /** 绕盘心 (360,360) 顺时针转 [deg] 度 */
    private fun rotate(x: Float, y: Float, deg: Float): FloatArray {
        val rad = Math.toRadians(deg.toDouble())
        val cs = Math.cos(rad).toFloat()
        val sn = Math.sin(rad).toFloat()
        val dx = x - 360f
        val dy = y - 360f
        return floatArrayOf(360f + dx * cs - dy * sn, 360f + dx * sn + dy * cs)
    }

    private fun send(tv: View, action: Int, x: Float, y: Float, t: Long) {
        val e = MotionEvent.obtain(0L, t, action, x, y, 0)
        tv.dispatchTouchEvent(e)
        e.recycle()
    }

    @Test
    fun tapOnToneArmTogglesWithoutScrubbing() {
        scrubStarts = 0; scrubEnds = 0; taps = 0
        val tv = turntable()
        val mid = armMid(tv)
        val t0 = SystemClock.uptimeMillis()
        send(tv, MotionEvent.ACTION_DOWN, mid[0], mid[1], t0)
        assertEquals("按下唱针不应该立刻开始擦洗", 0, scrubStarts)
        send(tv, MotionEvent.ACTION_UP, mid[0], mid[1], t0 + 60)
        assertEquals("轻点唱针 = 播放/暂停", 1, taps)
        assertEquals("轻点不应产生擦洗开始", 0, scrubStarts)
        assertEquals("轻点不应留下未收尾的擦洗", 0, scrubEnds)
    }

    @Test
    fun rotatingToneArmScrubsAndAlwaysEnds() {
        scrubStarts = 0; scrubEnds = 0; taps = 0
        val tv = turntable()
        val t0 = SystemClock.uptimeMillis()
        // 按住唱臂中点，绕唱片中心转 30°
        val mid = armMid(tv)
        val moved = rotate(mid[0], mid[1], 30f)
        send(tv, MotionEvent.ACTION_DOWN, mid[0], mid[1], t0)
        send(tv, MotionEvent.ACTION_MOVE, moved[0], moved[1], t0 + 80)
        assertEquals("转动唱针应开始擦洗", 1, scrubStarts)
        send(tv, MotionEvent.ACTION_UP, moved[0], moved[1], t0 + 200)
        assertEquals("松手必须收尾擦洗（否则计时器永久停摆）", 1, scrubEnds)
        assertEquals("擦洗不应被当成点击", 0, taps)
    }

    @Test
    fun navHasNoAccountButton() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val nav = findNav(act.window.decorView) ?: error("导航栏缺失")
        for (i in 0..3) {
            act.show(i)
            assertEquals("第 $i 页右上角不应再有账号按钮", 0, nav.rightIcon)
        }
        act.show(0)
        assertEquals("首页标题应为「唱片机」", "唱片机", nav.title)
    }

    @Test
    fun tabFollowsPageSwitch() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val tab = findAny(act.window.decorView, TabBarView::class.java) as? TabBarView ?: error("TabBar 缺失")
        act.show(1)
        assertEquals("搜索页应高亮搜索", 1, tab.selected)
        act.show(0)
        assertEquals("从搜索点歌回到播放页，高亮应回到唱机", 0, tab.selected)
    }

    @Test
    fun albumPageOpensAndBack() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        act.showAlbum(0L)
        assertEquals("专辑页不属于 Tab，唱机保持高亮", 0, tabOf(act))
        act.onBackPressed()
        assertEquals("返回键应回到唱机", 0, act.current)
    }

    private fun tabOf(act: MainActivity): Int =
        (findAny(act.window.decorView, TabBarView::class.java) as? TabBarView)?.selected ?: -1

    private fun findAny(root: View, cls: Class<out View>): View? {
        if (cls.isInstance(root)) return root
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                findAny(root.getChildAt(i), cls)?.let { return it }
            }
        }
        return null
    }

    private fun findNav(root: View): NavBarView? {
        if (root is NavBarView) return root
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) findNav(root.getChildAt(i))?.let { return it }
        }
        return null
    }
}
