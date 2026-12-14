package com.skeuo.music.player

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 多声道 → 立体声下混。
 *
 * 锁住一个具体的听感 bug：UAC 直出时如果设备只给立体声 alt，而音源是 5.1，
 * 以前只取前两声道 → 中置（人声）和环绕直接消失，听起来像"伴奏还在、人声没了"。
 * 现在按 ITU-R BS.775 的 -3dB 规则下混，LFE 丢弃。
 */
class PcmDownmixTest {

    private fun readS16(b: ByteArray, i: Int): Int =
        ((b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)).toShort().toInt()

    private fun readFloat(b: ByteArray, i: Int): Float = java.lang.Float.intBitsToFloat(
        (b[i].toInt() and 0xFF) or
            ((b[i + 1].toInt() and 0xFF) shl 8) or
            ((b[i + 2].toInt() and 0xFF) shl 16) or
            ((b[i + 3].toInt() and 0xFF) shl 24)
    )

    @Test
    fun fiveOneDownmixKeepsCenter() {
        val fs = 32767
        // FL=0.5  FR=0  FC=0.5  LFE=0.9  SL=0  SR=0
        val src = intArrayOf(fs / 2, 0, fs / 2, (fs * 0.9).toInt(), 0, 0)
        val dst = ByteArray(2 * 2)
        val n = PcmFormat.packSamples(src, 0, 1, 6, 16, 2, PcmFormat.ENC_16, dst)
        assertEquals(4, n)
        val l = readS16(dst, 0) / 32768f
        val r = readS16(dst, 2) / 32768f
        // L = 0.5 + 0.707*0.5 ≈ 0.854，R = 0.707*0.5 ≈ 0.354（LFE 不参与）
        assertEquals(0.854f, l, 0.01f)
        assertEquals(0.354f, r, 0.01f)
    }

    @Test
    fun centerOnlyGoesToBothChannels() {
        val fs = 32767
        // 只有中置有声：左右必须都能听到（人声不能丢）
        val src = intArrayOf(0, 0, fs, 0, 0, 0)
        val dst = ByteArray(4)
        PcmFormat.packSamples(src, 0, 1, 6, 16, 2, PcmFormat.ENC_16, dst)
        val l = readS16(dst, 0) / 32768f
        val r = readS16(dst, 2) / 32768f
        assertEquals(0.707f, l, 0.01f)
        assertEquals(0.707f, r, 0.01f)
    }

    @Test
    fun surroundGoesToItsOwnSide() {
        val fs = 32767
        // 只有 SL 有声：应只出现在左声道
        val src = intArrayOf(0, 0, 0, 0, fs, 0)
        val dst = ByteArray(4)
        PcmFormat.packSamples(src, 0, 1, 6, 16, 2, PcmFormat.ENC_16, dst)
        val l = readS16(dst, 0) / 32768f
        val r = readS16(dst, 2) / 32768f
        assertEquals(0.707f, l, 0.01f)
        assertEquals(0f, r, 0.001f)
    }

    @Test
    fun downmixClampsInsteadOfWrapping() {
        val fs = 32767
        // 全声道满量程：相加会超过 1.0，必须限幅，绝不能回绕成反相噪声
        val src = intArrayOf(fs, fs, fs, fs, fs, fs)
        val dst = ByteArray(4)
        PcmFormat.packSamples(src, 0, 1, 6, 16, 2, PcmFormat.ENC_16, dst)
        val l = readS16(dst, 0)
        val r = readS16(dst, 2)
        assertEquals(32767, l)
        assertEquals(32767, r)
    }

    @Test
    fun stereoToMonoAverages() {
        val src = intArrayOf(16384, 0)
        val dst = ByteArray(2)
        val n = PcmFormat.packSamples(src, 0, 1, 2, 16, 1, PcmFormat.ENC_16, dst)
        assertEquals(2, n)
        assertEquals(8192, readS16(dst, 0))
    }

    @Test
    fun extraOutputChannelsStaySilent() {
        // 2 声道源 → 6 声道 alt：多出来的声道必须静音（不能复制 L/R 进去）
        val src = intArrayOf(1000, -1000)
        val dst = ByteArray(6 * 2)
        val n = PcmFormat.packSamples(src, 0, 1, 2, 16, 6, PcmFormat.ENC_16, dst)
        assertEquals(12, n)
        assertEquals(1000, readS16(dst, 0))
        assertEquals(-1000, readS16(dst, 2))
        for (c in 2 until 6) assertEquals(0, readS16(dst, c * 2))
    }

    @Test
    fun floatConvertAlsoDownmixes() {
        val fs = 32767
        val src = intArrayOf(0, 0, fs, 0, 0, 0)
        // 源 16bit 6 声道 → 目标 float 立体声
        val inBytes = ByteArray(6 * 2)
        for (c in 0 until 6) {
            val v = src[c]
            inBytes[c * 2] = (v and 0xFF).toByte()
            inBytes[c * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        val out = ByteArray(2 * 4)
        val need = PcmFormat.convert(
            inBytes, inBytes.size, PcmFormat.ENC_16, 6, PcmFormat.ENC_FLOAT, 2, out
        )
        assertEquals(8, need)
        assertEquals(0.707f, readFloat(out, 0), 0.01f)
        assertEquals(0.707f, readFloat(out, 4), 0.01f)
    }

    @Test
    fun directCopyWhenChannelCountMatches() {
        // 同声道同编码必须走直通（bit-perfect 不能被动过）。12 字节 = 2 帧 × 2 声道 × 3 字节
        val src = ByteArray(12) { (it * 3).toByte() }
        val dst = ByteArray(12)
        val need = PcmFormat.convert(src, 12, PcmFormat.ENC_24, 2, PcmFormat.ENC_24, 2, dst)
        assertEquals(12, need)
        for (i in 0 until 12) assertEquals(src[i], dst[i])
    }
}
