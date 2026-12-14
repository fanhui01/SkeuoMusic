package com.skeuo.music.ui

import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import com.skeuo.music.util.AudioInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 音质拨轮 / FLAC 规格解析 / LCD 编码标签 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w412dp-h915dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class QualityTest {

    private fun wheel(): QualityWheel {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        return QualityWheel(ctx).apply {
            measure(
                View.MeasureSpec.makeMeasureSpec(198, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(186, View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 198, 186)
        }
    }

    private fun send(v: View, action: Int, x: Float, y: Float, t: Long) {
        val e = MotionEvent.obtain(0L, t, action, x, y, 0)
        v.dispatchTouchEvent(e)
        e.recycle()
    }

    @Test
    fun dragUpGoesHigherQuality() {
        val w = wheel()
        w.index = 1
        var picked = -1
        w.onPick = { picked = it }
        val t = SystemClock.uptimeMillis()
        // itemH = 12.5dp * 3 = 37.5px，向上拖 2 格 ≈ 75px
        send(w, MotionEvent.ACTION_DOWN, 99f, 140f, t)
        send(w, MotionEvent.ACTION_MOVE, 99f, 100f, t + 40)
        send(w, MotionEvent.ACTION_MOVE, 99f, 65f, t + 80)
        send(w, MotionEvent.ACTION_UP, 99f, 65f, t + 160)
        assertEquals("向上拨应升到 Hi-Res", 3, w.index)
        assertEquals("回调应带回新档位", 3, picked)
    }

    @Test
    fun dragDownGoesLowerQuality() {
        val w = wheel()
        w.index = 2
        var picked = -1
        w.onPick = { picked = it }
        val t = SystemClock.uptimeMillis()
        send(w, MotionEvent.ACTION_DOWN, 99f, 60f, t)
        send(w, MotionEvent.ACTION_MOVE, 99f, 100f, t + 40)
        send(w, MotionEvent.ACTION_MOVE, 99f, 140f, t + 80)
        send(w, MotionEvent.ACTION_UP, 99f, 140f, t + 160)
        assertEquals("向下拨应降到 STD", 0, w.index)
        assertEquals(0, picked)
    }

    @Test
    fun tapOnUpperItemSelectsIt() {
        val w = wheel()
        w.index = 2
        var picked = -1
        w.onPick = { picked = it }
        val t = SystemClock.uptimeMillis()
        // 轻点中心上方一格（-37.5px）
        send(w, MotionEvent.ACTION_DOWN, 99f, 93f - 38f, t)
        send(w, MotionEvent.ACTION_UP, 99f, 93f - 38f, t + 70)
        assertEquals("点上一格应选中 HQ", 1, w.index)
        assertEquals(1, picked)
    }

    @Test
    fun maxIndexBlocksHiRes() {
        val w = wheel()
        w.maxIndex = 2
        w.index = 2
        var picked = -1
        w.onPick = { picked = it }
        val t = SystemClock.uptimeMillis()
        // 想往上拨到 HI-RES，但音源最高只到 SQ
        send(w, MotionEvent.ACTION_DOWN, 99f, 140f, t)
        send(w, MotionEvent.ACTION_MOVE, 99f, 80f, t + 40)
        send(w, MotionEvent.ACTION_UP, 99f, 80f, t + 120)
        assertEquals("最高只到 SQ 时不能选 HI-RES", 2, w.index)
        assertTrue("不应该回调到 3", picked != 3)
    }

    @Test
    fun parseFlacHiResHeader() {
        // fLaC + STREAMINFO(0, len=34) + 20bit 采样率 96000 / 2ch / 24bit
        val b = ByteArray(64)
        b[0] = 'f'.code.toByte(); b[1] = 'L'.code.toByte(); b[2] = 'a'.code.toByte(); b[3] = 'C'.code.toByte()
        b[4] = 0x00; b[5] = 0x00; b[6] = 0x00; b[7] = 0x22
        val s = 8 + 10
        b[s] = 0x17; b[s + 1] = 0x70            // 96000
        b[s + 2] = 0x03                          // channels-1 = 1, bits 高位
        b[s + 3] = 0x70                          // bits-1 低 4 位 = 7
        val info = AudioInfo.parseFlac(b, b.size)
        assertNotNull(info)
        assertEquals(96_000, info!!.sampleRate)
        assertEquals(24, info.bits)
        assertEquals(2, info.channels)
    }

    @Test
    fun parseFlacCdHeader() {
        // 44100 / 2ch / 16bit
        val b = ByteArray(64)
        b[0] = 'f'.code.toByte(); b[1] = 'L'.code.toByte(); b[2] = 'a'.code.toByte(); b[3] = 'C'.code.toByte()
        b[4] = 0x00; b[5] = 0x00; b[6] = 0x00; b[7] = 0x22
        val s = 8 + 10
        val rate = 44100 // 0x0AC44
        b[s] = ((rate shr 12) and 0xFF).toByte()
        b[s + 1] = ((rate shr 4) and 0xFF).toByte()
        val bits = 16 - 1
        b[s + 2] = (((rate and 0x0F) shl 4) or (1 shl 1) or (bits shr 4)).toByte()
        b[s + 3] = ((bits and 0x0F) shl 4).toByte()
        val info = AudioInfo.parseFlac(b, b.size)
        assertNotNull(info)
        assertEquals(44_100, info!!.sampleRate)
        assertEquals(16, info.bits)
    }

    @Test
    fun rejectNonFlacBytes() {
        val b = ByteArray(64) { 0x41 }
        assertNull(AudioInfo.parseFlac(b, b.size))
    }

    @Test
    fun bitPerfectFlagPersists() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        com.skeuo.music.player.Player.stop(ctx)
        assertTrue("默认不开直出", !com.skeuo.music.player.Player.bitPerfect)
        com.skeuo.music.player.Player.setBitPerfect(true, ctx)
        assertTrue(com.skeuo.music.player.Player.bitPerfect)
        assertTrue("设置应写入 Prefs", com.skeuo.music.util.Prefs.bitPerfect)
        com.skeuo.music.player.Player.setBitPerfect(false, ctx)
        assertTrue(!com.skeuo.music.player.Player.bitPerfect)
    }

    @Test
    fun formatRateReadable() {
        assertEquals("44.1 kHz", AudioInfo.fmtRate(44_100))
        assertEquals("48 kHz", AudioInfo.fmtRate(48_000))
        assertEquals("96 kHz", AudioInfo.fmtRate(96_000))
        assertEquals("192 kHz", AudioInfo.fmtRate(192_000))
        assertTrue(AudioInfo.fmtRate(0).contains("--"))
    }
}
