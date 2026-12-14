package com.skeuo.music.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * PCM 格式转换。
 *
 * 锁住两个易错点：
 *  1. 24bit / 32bit 源必须真的被换算（按 16bit 直送会变成极强白噪声）；
 *  2. 输出到 UAC 时可能是 S24_3 / S32，字节序与对齐必须正确。
 */
class PcmFormatTest {

    private fun le(v: Int, bytes: Int): ByteArray =
        ByteArray(bytes) { i -> ((v shr (8 * i)) and 0xFF).toByte() }

    private fun readFloat(b: ByteArray, i: Int): Float = java.lang.Float.intBitsToFloat(
        (b[i].toInt() and 0xFF) or
            ((b[i + 1].toInt() and 0xFF) shl 8) or
            ((b[i + 2].toInt() and 0xFF) shl 16) or
            ((b[i + 3].toInt() and 0xFF) shl 24)
    )

    private fun readShort(b: ByteArray, i: Int): Int =
        ((b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)).toShort().toInt()

    private fun readInt(b: ByteArray, i: Int): Int =
        (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8) or
            ((b[i + 2].toInt() and 0xFF) shl 16) or ((b[i + 3].toInt() and 0xFF) shl 24)

    @Test
    fun pcm24ToFloatStereo() {
        // L = -8388608 (-1.0)  R = 4194304 (+0.5)
        val src = le(-8388608, 3) + le(4194304, 3)
        val need = PcmFormat.convertedSize(src.size, PcmFormat.ENC_24, 2, PcmFormat.ENC_FLOAT, 2)
        assertEquals("一个 24bit 立体声帧应转成 8 字节 float", 8, need)
        val dst = ByteArray(need)
        assertEquals(need, PcmFormat.convert(src, src.size, PcmFormat.ENC_24, 2, PcmFormat.ENC_FLOAT, 2, dst))
        assertEquals(-1f, readFloat(dst, 0), 1e-6f)
        assertEquals(0.5f, readFloat(dst, 4), 1e-6f)
    }

    @Test
    fun pcm24ToInt16() {
        val src = le(-8388608, 3) + le(4194304, 3)
        val dst = ByteArray(4)
        assertEquals(4, PcmFormat.convert(src, src.size, PcmFormat.ENC_24, 2, PcmFormat.ENC_16, 2, dst))
        // 满量程按 2^15 映射：-1.0 → -32768，+0.5 → 16384
        assertEquals(-32768, readShort(dst, 0))
        assertEquals(16384, readShort(dst, 2))
    }

    @Test
    fun pcm16ToFloat() {
        val src = le(16384, 2) + le(-16384, 2)
        val dst = ByteArray(8)
        assertEquals(8, PcmFormat.convert(src, src.size, PcmFormat.ENC_16, 2, PcmFormat.ENC_FLOAT, 2, dst))
        assertEquals(0.5f, readFloat(dst, 0), 1e-6f)
        assertEquals(-0.5f, readFloat(dst, 4), 1e-6f)
    }

    @Test
    fun pcm16To24ForUsb() {
        val src = le(16384, 2) + le(-16384, 2)
        val need = PcmFormat.convertedSize(src.size, PcmFormat.ENC_16, 2, PcmFormat.ENC_24, 2)
        assertEquals("S24_3LE：每采样 3 字节", 6, need)
        val dst = ByteArray(need)
        PcmFormat.convert(src, src.size, PcmFormat.ENC_16, 2, PcmFormat.ENC_24, 2, dst)
        // 0.5 → 4194304（0x400000），小端 00 00 40
        val pos = (dst[0].toInt() and 0xFF) or ((dst[1].toInt() and 0xFF) shl 8) or (dst[2].toInt() shl 16)
        assertEquals(0x400000, (pos shl 8) shr 8)
        // -0.5 → -4194304（0xC00000），24bit 补码
        val neg = (dst[3].toInt() and 0xFF) or ((dst[4].toInt() and 0xFF) shl 8) or (dst[5].toInt() shl 16)
        assertEquals(-4194304, (neg shl 8) shr 8)
    }

    @Test
    fun pcm16To32ForUsb() {
        val src = le(16384, 2)
        val dst = ByteArray(4)
        assertEquals(4, PcmFormat.convert(src, src.size, PcmFormat.ENC_16, 1, PcmFormat.ENC_32, 1, dst))
        assertEquals(1073741824, readInt(dst, 0))
    }

    @Test
    fun pcm32ToFloat() {
        val src = le(1073741824, 4) // 0.5
        val dst = ByteArray(4)
        assertEquals(4, PcmFormat.convert(src, src.size, PcmFormat.ENC_32, 1, PcmFormat.ENC_FLOAT, 1, dst))
        assertEquals(0.5f, readFloat(dst, 0), 1e-6f)
    }

    @Test
    fun pcm8ToFloat() {
        val src = byteArrayOf(192.toByte()) // 0.5
        val dst = ByteArray(4)
        assertEquals(4, PcmFormat.convert(src, 1, PcmFormat.ENC_8, 1, PcmFormat.ENC_FLOAT, 1, dst))
        assertEquals(0.5f, readFloat(dst, 0), 1e-6f)
    }

    @Test
    fun monoIsDuplicatedToStereo() {
        val src = le(4194304, 3) // 单声道 +0.5
        val need = PcmFormat.convertedSize(src.size, PcmFormat.ENC_24, 1, PcmFormat.ENC_FLOAT, 2)
        assertEquals(8, need)
        val dst = ByteArray(need)
        PcmFormat.convert(src, src.size, PcmFormat.ENC_24, 1, PcmFormat.ENC_FLOAT, 2, dst)
        assertEquals(0.5f, readFloat(dst, 0), 1e-6f)
        assertEquals(0.5f, readFloat(dst, 4), 1e-6f)
    }

    @Test
    fun pcm16StereoIsPassthrough() {
        val src = le(100, 2) + le(-100, 2)
        val dst = ByteArray(4)
        assertEquals(4, PcmFormat.convert(src, src.size, PcmFormat.ENC_16, 2, PcmFormat.ENC_16, 2, dst))
        assertEquals(100, readShort(dst, 0))
        assertEquals(-100, readShort(dst, 2))
    }

    /**
     * 2 声道源送进 6 声道输出：多出来的中置/低音/环绕必须是静音。
     * 以前 packSamples 把最后一个源声道复制过去，右声道会灌满 LFE。
     */
    @Test
    fun extraPackChannelsAreSilent() {
        val src = intArrayOf(1000, -1000)
        val dst = ByteArray(6 * 2)
        val n = PcmFormat.packSamples(src, 0, 1, 2, 16, 6, PcmFormat.ENC_16, dst)
        assertEquals(12, n)
        assertEquals(1000, readShort(dst, 0))
        assertEquals(-1000, readShort(dst, 2))
        assertEquals(0, readShort(dst, 4))
        assertEquals(0, readShort(dst, 6))
        assertEquals(0, readShort(dst, 8))
        assertEquals(0, readShort(dst, 10))
    }

    @Test
    fun monoPackIsDuplicated() {
        val dst = ByteArray(4)
        val n = PcmFormat.packSamples(intArrayOf(1234), 0, 1, 1, 16, 2, PcmFormat.ENC_16, dst)
        assertEquals(4, n)
        assertEquals(1234, readShort(dst, 0))
        assertEquals(1234, readShort(dst, 2))
    }

    /* ---------------- 软件音量 ---------------- */

    /**
     * 满档必须精确等于 1.0 —— 这是 bit-perfect 的底线。
     * 只要它不是 1.0f，packSamples/convert 就会放弃直通路径去做乘法，
     * 24bit 源配 S24 输出时那点舍入就不是"零转换"了。
     */
    @Test
    fun fullVolumeIsUnityGain() {
        assertEquals(1f, PcmFormat.gainOf(1000), 0f)
        assertEquals(1f, PcmFormat.gainOf(2000), 0f)      // 越界也要夹到满档
        assertEquals(0.0, PcmFormat.dbOf(1000), 0.0)
    }

    @Test
    fun zeroVolumeIsSilence() {
        assertEquals(0f, PcmFormat.gainOf(0), 0f)
        assertEquals(0f, PcmFormat.gainOf(-50), 0f)
    }

    /** 半程大约 -30dB（线性 dB 曲线的中点） */
    @Test
    fun volumeFollowsDbCurve() {
        assertEquals(-30.0, PcmFormat.dbOf(500), 0.001)
        assertEquals(0.0316f, PcmFormat.gainOf(500), 0.001f)
        // 单调：档位越大增益越大
        var prev = -1f
        for (v in 0..1000 step 50) {
            val g = PcmFormat.gainOf(v)
            assertTrue("档位 $v 的增益应不小于上一档", g >= prev)
            prev = g
        }
    }

    /** 不传 gain（默认 1f）时行为与加这个功能之前完全一致 —— 保护既有调用点 */
    @Test
    fun defaultGainKeepsSamplesIntact() {
        val src = intArrayOf(1_000_000, -1_000_000)
        val dst = ByteArray(6)
        val n = PcmFormat.packSamples(src, 0, 1, 2, 24, 2, PcmFormat.ENC_24, dst)
        assertEquals(6, n)
        // 24bit 源配 S24_3：纯字节重排，1_000_000 = 0x0F4240
        assertEquals(0x40.toByte(), dst[0])
        assertEquals(0x42.toByte(), dst[1])
        assertEquals(0x0F.toByte(), dst[2])
    }

    /** 衰减真的作用在样本上，且满档时逐字节相同 */
    @Test
    fun gainScalesPackedSamples() {
        val src = intArrayOf(1_000_000, -1_000_000)
        val full = ByteArray(6)
        val half = ByteArray(6)
        PcmFormat.packSamples(src, 0, 1, 2, 24, 2, PcmFormat.ENC_24, full, 1f)
        PcmFormat.packSamples(src, 0, 1, 2, 24, 2, PcmFormat.ENC_24, half, PcmFormat.gainOf(500))
        // 半程 -30dB ≈ 0.0316 倍
        val expect = (1_000_000 * PcmFormat.gainOf(500).toDouble()).roundToInt()
        assertEquals(expect, readS24(half, 0))
        assertEquals(-expect, readS24(half, 3))
        assertTrue("衰减后必须比原样小", abs(readS24(half, 0)) < abs(readS24(full, 0)))
    }

    /** gain=1 时 convert 走 memcpy；gain<1 时必须放弃直通去做衰减 */
    @Test
    fun gainDisablesPassthrough() {
        val src = ByteArray(8)
        // 两个 16bit 样本：0x7FFF / -0x7FFF 附近
        src[0] = 0x00; src[1] = 0x20
        src[2] = 0x00; src[3] = 0xE0.toByte()
        src[4] = 0x00; src[5] = 0x20
        src[6] = 0x00; src[7] = 0xE0.toByte()

        val passthrough = ByteArray(8)
        PcmFormat.convert(src, 8, PcmFormat.ENC_16, 2, PcmFormat.ENC_16, 2, passthrough)
        assertTrue("同格式同声道且不动音量时应逐字节相同", src.contentEquals(passthrough))

        val quiet = ByteArray(8)
        PcmFormat.convert(src, 8, PcmFormat.ENC_16, 2, PcmFormat.ENC_16, 2, quiet, PcmFormat.gainOf(500))
        assertFalse("衰减后不能再是原样", src.contentEquals(quiet))
        assertTrue("衰减后幅度必须变小", abs(readShort(quiet, 0)) < abs(readShort(src, 0)))
    }

    /** 静音档要真的全 0，不能留 -60dB 的底噪 */
    @Test
    fun muteProducesSilence() {
        val src = intArrayOf(20000, -20000)
        val dst = ByteArray(4)
        PcmFormat.packSamples(src, 0, 1, 2, 16, 2, PcmFormat.ENC_16, dst, PcmFormat.gainOf(0))
        assertEquals(0, readShort(dst, 0))
        assertEquals(0, readShort(dst, 2))
    }

    private fun readS24(b: ByteArray, o: Int): Int {
        var v = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16)
        if (v and 0x800000 != 0) v -= 0x1000000
        return v
    }
}
