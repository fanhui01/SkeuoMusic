package com.skeuo.music.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 多声道 USB alt 的声道映射：前两声道保留，多出来的声道必须静音 */
class PcmChannelTest {

    private fun le16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())

    @Test
    fun stereo_to_four_channels_keeps_front_pair_and_mutes_the_rest() {
        val src = le16(1000) + le16(2000)      // 一帧立体声
        val dst = ByteArray(8)                  // 4ch × 2B
        val n = PcmFormat.convert(src, src.size, PcmFormat.ENC_16, 2, PcmFormat.ENC_16, 4, dst)
        assertEquals(8, n)
        assertEquals(1000f / 32768f, PcmFormat.sampleAt(dst, 0, PcmFormat.ENC_16), 1e-5f)
        assertEquals(2000f / 32768f, PcmFormat.sampleAt(dst, 2, PcmFormat.ENC_16), 1e-5f)
        assertEquals(0f, PcmFormat.sampleAt(dst, 4, PcmFormat.ENC_16), 0f)
        assertEquals(0f, PcmFormat.sampleAt(dst, 6, PcmFormat.ENC_16), 0f)
    }

    @Test
    fun mono_is_duplicated_to_all_channels() {
        val src = le16(16384)
        val dst = ByteArray(8)
        PcmFormat.convert(src, src.size, PcmFormat.ENC_16, 1, PcmFormat.ENC_16, 4, dst)
        for (ch in 0 until 4) {
            assertTrue(PcmFormat.sampleAt(dst, ch * 2, PcmFormat.ENC_16) > 0.4f)
        }
    }
}
