package com.skeuo.music.ui

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import com.skeuo.music.App
import com.skeuo.music.util.Prefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 横向滑动：只有「我的 ↔ 设置」这一级响应，其它页面一律不接管。
 *
 *  · 在「我的」页左滑 → 进设置
 *  · 在设置页右滑 → 回「我的」
 *  · Tab 之间不再有横滑（切 Tab 只走底部栏）
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h800dp-xhdpi")
class GestureNavTest {

    @Before
    fun setup() {
        App.ctx
        Prefs.cookie = "MUSIC_U=test; __csrf=test"
        Prefs.uid = 123456L
        Prefs.nickname = "测试用户"
    }

    @After
    fun tearDown() {
        Prefs.logout()
    }

    private fun content(act: MainActivity): View =
        MainActivity::class.java.getDeclaredField("content").apply { isAccessible = true }
            .get(act) as View

    /** 在内容区上模拟一次横向滑动 */
    private fun swipe(act: MainActivity, from: Float, to: Float) {
        val host = content(act)
        host.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY)
        )
        host.layout(0, 0, 1080, 1600)

        val t = SystemClock.uptimeMillis()
        val y = 800f
        host.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, from, y, 0))
        host.dispatchTouchEvent(MotionEvent.obtain(t, t + 40, MotionEvent.ACTION_MOVE, (from + to) / 2f, y, 0))
        host.dispatchTouchEvent(MotionEvent.obtain(t, t + 80, MotionEvent.ACTION_MOVE, to, y, 0))
        host.dispatchTouchEvent(MotionEvent.obtain(t, t + 120, MotionEvent.ACTION_UP, to, y, 0))
    }

    private fun activityAt(page: Int): MainActivity {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        act.show(page)
        return act
    }

    @Test
    fun swipeLeftFromProfileOpensSettings() {
        val act = activityAt(3)
        swipe(act, 900f, 120f)
        assertEquals("「我的」页左滑应进入设置", 5, act.current)
    }

    @Test
    fun swipeRightFromSettingsGoesBackToProfile() {
        val act = activityAt(5)
        swipe(act, 120f, 900f)
        assertEquals("设置页右滑应回「我的」", 3, act.current)
    }

    @Test
    fun profileRightSwipeDoesNothing() {
        val act = activityAt(3)
        swipe(act, 120f, 900f)
        assertEquals("「我的」再往右滑没有去处，应该原地不动", 3, act.current)
    }

    @Test
    fun settingsLeftSwipeDoesNothing() {
        val act = activityAt(5)
        swipe(act, 900f, 120f)
        assertEquals("设置页再往左滑没有去处，应该原地不动", 5, act.current)
    }

    @Test
    fun searchPageIgnoresHorizontalSwipe() {
        val act = activityAt(1)
        swipe(act, 900f, 120f)
        assertEquals("搜索页不再响应横滑切 Tab", 1, act.current)
    }

    @Test
    fun commentsPageIgnoresHorizontalSwipe() {
        val act = activityAt(2)
        swipe(act, 120f, 900f)
        assertEquals("评论页不再响应横滑切 Tab", 2, act.current)
    }

    @Test
    fun turntablePageKeepsRecordGestures() {
        val act = activityAt(0)
        swipe(act, 900f, 120f)
        assertEquals("唱片机页的横向手势留给唱片", 0, act.current)
    }

    @Test
    fun shortSwipeDoesNotSwitch() {
        val act = activityAt(3)
        swipe(act, 500f, 560f)
        assertEquals("位移过小不该切页", 3, act.current)
    }
}
