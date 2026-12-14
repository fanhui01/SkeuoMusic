package com.skeuo.music.ui

import android.widget.FrameLayout
import com.skeuo.music.util.Lrc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 歌词「跟手」行为的回归测试。
 *
 * 背景：seek 后歌词曾经不跟 / 加速追赶，两个成因都在这里钉住——
 * 1) 大跳变必须瞬移到新行（指数平滑只该用于相邻行切换）；
 * 2) 手动浏览窗口（manualUntil）会被大跳变清除。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LyricsFollowTest {

    private fun view(): LyricsView {
        val act = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val v = LyricsView(act)
        val host = FrameLayout(v.context)
        host.addView(v, FrameLayout.LayoutParams(600, 800))
        host.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(600, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY)
        )
        host.layout(0, 0, 600, 800)
        return v
    }

    private fun lrc(): List<Lrc.Line> = (0 until 40).map {
        Lrc.Line(it * 10_000L, "第$it 行")
    }

    @Test
    fun smallStepGlidesSmoothly() {
        val v = view()
        v.lines = lrc()
        v.progress(5_000)
        v.draw(android.graphics.Canvas())
        val before = v.centerForTest()
        v.progress(10_500)
        v.draw(android.graphics.Canvas())
        val after = v.centerForTest()
        // 相邻行切换：平滑滚动，不能瞬移（否则行与行之间没有「滑过去」的质感）
        assertTrue(
            "相邻行之间应该有平滑过渡，before=$before after=$after",
            after != before && kotlin.math.abs(after - before) < 400f
        )
    }

    @Test
    fun bigSeekSnapsToTargetImmediately() {
        val v = view()
        v.lines = lrc()
        v.progress(5_000)
        v.draw(android.graphics.Canvas())
        val c1 = v.centerForTest()
        // 拖唱盘跳到 300 秒外：歌词必须立刻停在新行，而不是先慢后快地飘过去
        v.progress(305_000)
        v.draw(android.graphics.Canvas())
        val c2 = v.centerForTest()
        v.progress(305_100)
        v.draw(android.graphics.Canvas())
        val c3 = v.centerForTest()
        assertEquals("大跳变后第一帧就应吸附到位", c2, c3, 0.01f)
        assertTrue(
            "吸附后与再下一帧位置一致，说明没有残留追赶，c1=$c1 c2=$c2",
            c2 != c1
        )
    }

    @Test
    fun bigSeekClearsManualBrowseWindow() {
        val v = view()
        v.lines = lrc()
        v.progress(5_000)
        v.draw(android.graphics.Canvas())
        // 模拟手动翻歌词：直接上抛一个拖动手势
        v.dispatchTouchEvent(
            android.view.MotionEvent.obtain(0, 100, android.view.MotionEvent.ACTION_DOWN, 300f, 400f, 0)
        )
        v.dispatchTouchEvent(
            android.view.MotionEvent.obtain(0, 150, android.view.MotionEvent.ACTION_MOVE, 300f, 300f, 0)
        )
        v.dispatchTouchEvent(
            android.view.MotionEvent.obtain(0, 200, android.view.MotionEvent.ACTION_UP, 300f, 300f, 0)
        )
        // 拖唱盘大跳变
        v.progress(300_000)
        v.draw(android.graphics.Canvas())
        v.progress(300_200)
        v.draw(android.graphics.Canvas())
        v.progress(301_000)
        v.draw(android.graphics.Canvas())
        // 手动窗口已被 seek 清掉：歌词中心应继续跟着新位置走，不再被钉住
        val a = v.centerForTest()
        v.progress(320_000)
        v.draw(android.graphics.Canvas())
        val b = v.centerForTest()
        assertTrue("seek 后歌词应恢复自动跟随，a=$a b=$b", a != b)
    }
}
