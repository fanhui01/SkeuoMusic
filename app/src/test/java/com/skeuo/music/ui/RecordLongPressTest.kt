package com.skeuo.music.ui

import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.skeuo.music.App
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * 唱片的长按与点击要严格分开：
 *  · 按住不动 620ms → 进专辑页，且不再补一次"播放/暂停"
 *  · 轻点 → 播放/暂停
 *  · 手指一移动（擦洗 / 抽纸切歌）→ 取消长按
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h800dp-xhdpi")
class RecordLongPressTest {

    @Before
    fun setup() {
        App.ctx
    }

    private class Rec : TurntableView.Listener {
        var taps = 0
        var longs = 0
        override fun onScrubStart() {}
        override fun onScrubTo(ms: Long) {}
        override fun onScrubEnd(ms: Long) {}
        override fun onTap() { taps++ }
        override fun onSwitch(dir: Int) {}
        override fun onLongPress() { longs++ }
    }

    private fun view(): Pair<TurntableView, Rec> {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val v = TurntableView(ctx)
        val rec = Rec()
        v.listener = rec
        v.measure(
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY)
        )
        v.layout(0, 0, 600, 600)
        return v to rec
    }

    private fun TurntableView.down(t: Long, x: Float, y: Float) =
        dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0))

    private fun TurntableView.up(t: Long, x: Float, y: Float) =
        dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_UP, x, y, 0))

    @Test
    fun holdOpensAlbumWithoutTogglingPlayback() {
        val (v, rec) = view()
        val t = SystemClock.uptimeMillis()
        v.down(t, 300f, 300f)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700))
        v.up(SystemClock.uptimeMillis(), 300f, 300f)

        assertEquals("长按应触发一次专辑入口", 1, rec.longs)
        assertEquals("长按之后不该再补一次点击", 0, rec.taps)
    }

    @Test
    fun quickTapStillTogglesPlayback() {
        val (v, rec) = view()
        val t = SystemClock.uptimeMillis()
        v.down(t, 300f, 300f)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(80))
        v.up(SystemClock.uptimeMillis(), 300f, 300f)

        assertEquals("轻点不该触发长按", 0, rec.longs)
        assertEquals("轻点应播放/暂停", 1, rec.taps)
    }

    @Test
    fun movingFingerCancelsLongPress() {
        val (v, rec) = view()
        val t = SystemClock.uptimeMillis()
        v.down(t, 300f, 300f)
        v.dispatchTouchEvent(MotionEvent.obtain(t, t + 30, MotionEvent.ACTION_MOVE, 360f, 300f, 0))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700))
        v.up(SystemClock.uptimeMillis(), 360f, 300f)

        assertEquals("手指移动过就不该判定为长按", 0, rec.longs)
    }

}
