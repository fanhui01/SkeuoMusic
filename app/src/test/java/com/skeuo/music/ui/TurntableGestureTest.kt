package com.skeuo.music.ui

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** 唱片机手势：单击 = 暂停/播放，左右滑 = 切歌 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h800dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TurntableGestureTest {

    private lateinit var tv: TurntableView
    private var taps = 0
    private var switchSum = 0
    private var scrubStarts = 0
    private var scrubEnds = 0

    @Before
    fun setup() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        taps = 0
        switchSum = 0
        scrubStarts = 0
        scrubEnds = 0
        tv = TurntableView(ctx).apply {
            maxSizeDp = 240f
            listener = object : TurntableView.Listener {
                override fun onScrubStart() { scrubStarts++ }
                override fun onScrubTo(ms: Long) { }
                override fun onScrubEnd(ms: Long) { scrubEnds++ }
                override fun onTap() { taps++ }
                override fun onSwitch(dir: Int) { switchSum += dir }
            }
            positionProvider = { 30_000L }
            durationMs = 120_000L
        }
        tv.measure(
            View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY)
        )
        tv.layout(0, 0, 720, 720)
    }

    private fun send(action: Int, x: Float, y: Float, t: Long) {
        val e = MotionEvent.obtain(0L, t, action, x, y, 0)
        tv.dispatchTouchEvent(e)
        e.recycle()
    }

    @Test
    fun tapOnRecordTogglesPlayback() {
        val t0 = SystemClock.uptimeMillis()
        send(MotionEvent.ACTION_DOWN, 240f, 360f, t0)
        send(MotionEvent.ACTION_UP, 241f, 360f, t0 + 80)
        assertEquals("轻点唱片应触发播放/暂停", 1, taps)
        assertEquals("轻点不应切歌", 0, switchSum)
    }

    @Test
    fun horizontalSwipeDoesNotSwitchAnymore() {
        val t0 = SystemClock.uptimeMillis()
        send(MotionEvent.ACTION_DOWN, 430f, 430f, t0)
        send(MotionEvent.ACTION_MOVE, 300f, 430f, t0 + 40)
        send(MotionEvent.ACTION_MOVE, 200f, 430f, t0 + 80)
        send(MotionEvent.ACTION_UP, 200f, 430f, t0 + 120)
        ShadowLooper.idleMainLooper(800, TimeUnit.MILLISECONDS)
        assertEquals("切歌只认竖向：左滑不应切歌", 0, switchSum)
        assertEquals("滑动不应被当成点击", 0, taps)
    }

    @Test
    fun swipeUpGoesNext() {
        val t0 = SystemClock.uptimeMillis()
        send(MotionEvent.ACTION_DOWN, 360f, 560f, t0)
        send(MotionEvent.ACTION_MOVE, 362f, 460f, t0 + 40)
        send(MotionEvent.ACTION_MOVE, 360f, 320f, t0 + 90)
        send(MotionEvent.ACTION_UP, 360f, 320f, t0 + 130)
        ShadowLooper.idleMainLooper(900, TimeUnit.MILLISECONDS)
        assertEquals("上滑（抽纸）应切到下一首", 1, switchSum)
        assertEquals("竖向滑不应被当成点击", 0, taps)
    }

    @Test
    fun swipeDownGoesPrev() {
        val t0 = SystemClock.uptimeMillis()
        send(MotionEvent.ACTION_DOWN, 360f, 260f, t0)
        send(MotionEvent.ACTION_MOVE, 358f, 360f, t0 + 40)
        send(MotionEvent.ACTION_MOVE, 360f, 500f, t0 + 90)
        send(MotionEvent.ACTION_UP, 360f, 500f, t0 + 130)
        ShadowLooper.idleMainLooper(900, TimeUnit.MILLISECONDS)
        assertEquals("下滑（放回去）应切到上一首", -1, switchSum)
        assertEquals("竖向滑不应被当成点击", 0, taps)
    }

    @Test
    fun smallVerticalBounceIsNotASwitch() {
        val t0 = SystemClock.uptimeMillis()
        send(MotionEvent.ACTION_DOWN, 360f, 400f, t0)
        send(MotionEvent.ACTION_MOVE, 360f, 430f, t0 + 60)
        send(MotionEvent.ACTION_UP, 360f, 430f, t0 + 120)
        ShadowLooper.idleMainLooper(900, TimeUnit.MILLISECONDS)
        assertEquals("小幅竖向拖动不应切歌", 0, switchSum)
    }

    @Test
    fun tapWithoutDismissDoesNotScrub() {
        val t0 = SystemClock.uptimeMillis()
        send(MotionEvent.ACTION_DOWN, 240f, 360f, t0)
        send(MotionEvent.ACTION_UP, 240f, 360f, t0 + 60)
        assertEquals("普通点击不应触发擦洗", 0, scrubStarts)
    }
}
