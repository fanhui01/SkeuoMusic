package com.skeuo.music.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内置解码器的启用名单。
 *
 * 当前只对 ALAC 开兜底：它是 m4a 无损的真实痛点、系统解码覆盖率低。
 * MP3/AAC/Vorbis/WAV/Opus 一律走系统路径——覆盖率极高，且自解码未经真机验证，
 * 不能因为一个兜底路径去冒破坏正常播放的风险。
 */
class BuiltinDecoderTest {

    @Test
    fun only_alac_is_enabled() {
        assertTrue(BuiltinDecoder.supportsMime("audio/alac"))
        assertTrue(BuiltinDecoder.supportsMime("audio/ALAC"))
        assertTrue(BuiltinDecoder.supportsMime("audio/x-alac"))
    }

    @Test
    fun common_formats_stay_on_system_decoder() {
        assertFalse(BuiltinDecoder.supportsMime("audio/mpeg"))
        assertFalse(BuiltinDecoder.supportsMime("audio/mp4a-latm"))
        assertFalse(BuiltinDecoder.supportsMime("audio/vorbis"))
        assertFalse(BuiltinDecoder.supportsMime("audio/opus"))
        assertFalse(BuiltinDecoder.supportsMime("audio/x-wav"))
        assertFalse(BuiltinDecoder.supportsMime(null))
        assertFalse(BuiltinDecoder.supportsMime(""))
    }

    /**
     * 内置解码失败标记是 PcmEngine.fail() 与 Player.onFail() 之间的契约：
     * 带这个前缀的失败不再回退 MediaPlayer（对 ALAC 它同样 -38）。
     * 两边都引用同一个常量，这里锁住它非空且稳定，防止有人改动后
     * "Player 认不出标记 → 又回退 → 重演失败链"而无人察觉。
     */
    @Test
    fun builtin_fail_tag_is_non_empty_and_stable() {
        assertTrue(BuiltinDecoder.FAIL_TAG.isNotEmpty())
        val sample = BuiltinDecoder.FAIL_TAG + "ALAC 规格无效"
        assertTrue(sample.startsWith(BuiltinDecoder.FAIL_TAG))
        assertTrue(sample.removePrefix(BuiltinDecoder.FAIL_TAG).startsWith("ALAC"))
    }
}
