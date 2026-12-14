package com.skeuo.music.player

import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 独占/直出通道播放恢复回归：输出初始化未完成时点播放不能把引擎误拆。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PcmResumeTest {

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

    private fun hookFail(e: PcmEngine, onFail: (String) -> Unit): ((String) -> Unit) {
        val f = PcmEngine::class.java.getDeclaredField("onFail")
        f.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val original = f.get(e) as (String) -> Unit
        f.set(e, onFail)
        return original
    }

    @Test
    fun play_while_output_is_still_opening_keeps_playing() {
        // 首播 / 切独占重建输出期间用户点播放：解码线程还活着但 sink 尚未建好，
        // 以前这里会误判"输出已释放"并把引擎拆掉，导致第一下播放被吞。
        val e = engine()
        var fails = 0
        val original = hookFail(e) { fails++ }
        val worker = Thread {
            try { Thread.sleep(5_000) } catch (t: InterruptedException) { }
        }.apply { isDaemon = true; start() }
        put(e, "thread", worker)
        e.play()
        assertTrue("输出初始化中应保持 playing=true", e.isPlaying)
        assertEquals("不应触发输出已释放失败回调", 0, fails)
        worker.interrupt()
        worker.join(1_000)
        hookFail(e, original)
    }

    @Test
    fun play_without_live_output_or_worker_reports_released() {
        val e = engine()
        var fails = 0
        val original = hookFail(e) { fails++ }
        e.play()
        assertFalse("没有存活解码线程时不能假装在播放", e.isPlaying)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, fails)
        hookFail(e, original)
    }

    @Test
    fun pause_and_play_reset_watchdog_state() {
        val e = engine()
        put(e, "lastFramesSeen", 123L)
        put(e, "lastFramesAt", 456L)
        put(e, "lastWatchAt", 789L)
        put(e, "nudgedAt", 1011L)
        e.pause()
        val f1 = PcmEngine::class.java.getDeclaredField("lastFramesAt").apply { isAccessible = true }
        val f2 = PcmEngine::class.java.getDeclaredField("nudgedAt").apply { isAccessible = true }
        assertEquals("暂停后应清掉看门狗时间戳", 0L, f1.getLong(e))
        assertEquals(0L, f2.getLong(e))
        put(e, "lastFramesAt", 999L)
        e.play()
        assertEquals("恢复播放后应重置看门狗", 0L, f1.getLong(e))
    }
}
