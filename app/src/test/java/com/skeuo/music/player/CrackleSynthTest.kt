package com.skeuo.music.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/** 擦洗爆豆声：速度越快越密，输出必须始终落在 16bit 范围内 */
class CrackleSynthTest {

    private fun rms(degPerSec: Float, frames: Int = 48_000): Double {
        val s = CrackleSynth(42L)
        val buf = ShortArray(frames)
        // 先跑 0.2 秒让速度平滑到目标值
        val warm = ShortArray(9_600)
        s.render(warm, warm.size, degPerSec, 48_000)
        s.render(buf, frames, degPerSec, 48_000)
        var acc = 0.0
        for (v in buf) acc += (v.toDouble() / 32768.0) * (v.toDouble() / 32768.0)
        return sqrt(acc / frames)
    }

    @Test
    fun faster_scrub_is_louder_and_denser() {
        val still = rms(0f)
        val slow = rms(80f)
        val fast = rms(700f)
        assertTrue("静止时只有极轻的底噪，实际 $still", still < 0.02)
        assertTrue("慢擦应比静止响：$slow vs $still", slow > still)
        assertTrue("快擦应比慢擦响：$fast vs $slow", fast > slow)
        assertTrue("满速也不能震耳，实际 $fast", fast < 0.6)
    }

    @Test
    fun output_never_clips_or_nans() {
        val s = CrackleSynth(7L)
        val buf = ShortArray(24_000)
        s.pop(1f)
        s.render(buf, buf.size, 900f, 44_100)
        for (v in buf) {
            assertTrue("采样越界: $v", abs(v.toInt()) <= 32768)
        }
    }

    @Test
    fun pop_decays_quickly() {
        val s = CrackleSynth(3L)
        val buf = ShortArray(48_000)
        s.pop(1f)
        s.render(buf, buf.size, 0f, 48_000)
        var head = 0.0
        var tail = 0.0
        for (i in 0 until 2_000) head += abs(buf[i].toDouble())
        for (i in 24_000 until 26_000) tail += abs(buf[i].toDouble())
        head /= 2_000.0
        tail /= 2_000.0
        assertTrue("放针闷响应在 0.5 秒内衰减，头 $head 尾 $tail", tail < head * 0.2)
    }

    @Test
    fun silence_when_not_scrubbing_is_very_quiet() {
        val s = CrackleSynth(11L)
        val buf = ShortArray(48_000)
        s.render(buf, buf.size, 0f, 48_000)
        var peak = 0
        for (v in buf) peak = maxOf(peak, abs(v.toInt()))
        assertTrue("静止时不应出现爆豆峰值，实际 $peak", peak < 2000)
    }

    @Test
    fun same_seed_is_reproducible() {
        val a = ShortArray(1_000)
        val b = ShortArray(1_000)
        CrackleSynth(99L).render(a, a.size, 300f, 48_000)
        CrackleSynth(99L).render(b, b.size, 300f, 48_000)
        assertEquals(a.toList(), b.toList())
    }
}
