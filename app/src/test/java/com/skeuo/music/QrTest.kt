package com.skeuo.music

import com.skeuo.music.util.Qr
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * QR 编码器自检（不需要 Android 运行时）。
 * 完整正确性由外部解码器（OpenCV / zxing）验证：1~10 版本 × L/M 两级全部可扫。
 */
class QrTest {

    private val loginUrl = "https://music.163.com/login?codekey=3d1e6b8f0a4f4b8ba0f6c5d2e9a7b1c4"

    @Test
    fun loginUrlUsesVersionFour() {
        val m = Qr.encode(loginUrl, Qr.Level.L)
        assertEquals(33, m.size) // v1 + 4 * (4 - 1) = 33
    }

    @Test
    fun finderPatternsAreDrawn() {
        val m = Qr.encode(loginUrl, Qr.Level.L)
        val n = m.size - 1
        // 左上
        assertTrue(m[0, 0] && m[6, 0] && m[0, 6] && m[6, 6])
        assertTrue(m[3, 3] && !m[3, 5]) // 3x3 实心 + 外圈分隔亮一环
        // 右上、左下
        assertTrue(m[n, 0] && m[n - 6, 0] && m[n, 6])
        assertTrue(m[0, n] && m[6, n] && m[0, n - 6])
    }

    @Test
    fun timingPatternsAlternate() {
        val m = Qr.encode(loginUrl, Qr.Level.L)
        val n = m.size
        var expect = true
        for (x in 8 until n - 8) {
            assertEquals("横向时序 x=$x", expect, m[x, 6])
            expect = !expect
        }
        expect = true
        for (y in 8 until n - 8) {
            assertEquals("纵向时序 y=$y", expect, m[6, y])
            expect = !expect
        }
    }

    @Test
    fun versionGrowsWithPayload() {
        var last = 0
        for (len in 1..260 step 7) {
            val size = Qr.encode("a".repeat(len), Qr.Level.L).size
            assertTrue("版本应单调不减", size >= last)
            last = size
        }
        assertEquals(57, last) // 260 字节落在版本 10（size = 17 + 4 * 10）
    }

    @Test
    fun tooLongIsRejected() {
        val sb = StringBuilder()
        repeat(400) { sb.append('x') }
        try {
            Qr.encode(sb.toString(), Qr.Level.M)
            throw AssertionError("超长内容应当报错")
        } catch (e: IllegalArgumentException) {
            // 预期
        }
    }
}
