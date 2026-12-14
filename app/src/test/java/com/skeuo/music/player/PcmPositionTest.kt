package com.skeuo.music.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * 进度条"暂停后继续跳"的回归测试。
 *
 * 直出通道的位置来自输出端已消费的帧数；UAC 为了不断流，暂停后仍会送静音，
 * 某些设备会继续上报消费量。PcmEngine 必须在暂停瞬间冻结位置。
 */
class PcmPositionTest {

    private fun engine(): PcmEngine = PcmEngine(
        url = "https://example.invalid/a.flac",
        headers = emptyMap(),
        startAtMs = 0,
        usb = null,
        exclusive = false,
        usbOpener = null,
        loopProvider = { false },
        onReady = { _, _, _, _, _, _ -> },
        onDone = { },
        onFail = { }
    )

    private fun put(obj: Any, name: String, v: Any) {
        val f = obj.javaClass.getDeclaredField(name)
        f.isAccessible = true
        when (v) {
            is Int -> f.setInt(obj, v)
            is Boolean -> f.setBoolean(obj, v)
            else -> f.set(obj, v)
        }
    }

    @Test
    fun paused_position_is_frozen() {
        val e = engine()
        put(e, "frozenMs", 12_345)
        assertEquals(12_345, e.positionMs)
    }

    @Test
    fun paused_position_never_exceeds_duration() {
        val e = engine()
        put(e, "durationMs", 60_000)
        put(e, "frozenMs", 90_000)
        assertEquals(60_000, e.positionMs)
    }

    @Test
    fun position_is_unknown_before_format_is_known() {
        // 刚 new 出来的通道还没解封装，sampleRate 为 0：上层不能被这个 0 骗到
        val e = engine()
        assertFalse(e.positionKnown)
        assertEquals(0, e.positionMs)
    }

    @Test
    fun seek_while_paused_moves_the_frozen_position() {
        val e = engine()
        put(e, "frozenMs", 1_000)
        e.seekTo(30_000)
        assertEquals(30_000, e.positionMs)
    }
}
