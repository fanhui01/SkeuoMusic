package com.skeuo.music.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 中途打开 DAC 独占导致"进度/歌词归零"的回归测试。
 *
 * 现场：切独占时旧输出先被拆掉、新输出还在建，这期间后端报不出位置。
 * 旧实现把这段"不知道"当成 0 报给界面，限幅器又把 0 记成锚点，
 * 等新通道报回 02:13 时被 1.5 倍速压住，要爬一两分钟——用户看到的就是"进度重置"。
 */
class ProgressGateTest {

    @Test
    fun rebuild_does_not_drag_anchor_to_zero() {
        val g = ProgressGate()
        g.reset()
        g.hold(133_000)

        // 新通道就绪后第一次上报真实位置：必须立刻采用，而不是从 0 爬
        assertEquals(133_000, g.accept(133_000, 1_000L))
        assertEquals(133_250, g.accept(133_250, 1_250L))
    }

    @Test
    fun backend_restarting_from_zero_is_followed_not_pinned() {
        val g = ProgressGate()
        g.reset()
        g.accept(133_000, 0L)
        g.accept(133_200, 250L)
        // 后端真的从头计数（不是用户 seek，seek 会先 reset）：
        // 宁可跟着退回 00:00，也不能把界面钉死在 02:13 再也不动
        assertEquals(0, g.accept(0, 300L))
        assertEquals(120, g.accept(120, 400L))
    }

    @Test
    fun forward_runaway_is_still_clamped() {
        val g = ProgressGate()
        g.reset()
        g.accept(10_000, 0L)
        // 1 秒跳了 60 秒：按 1.5 倍 + 250ms 余量收住
        assertEquals(11_750, g.accept(70_000, 1_000L))
    }

    @Test
    fun seek_resets_the_gate() {
        val g = ProgressGate()
        g.reset()
        g.accept(10_000, 0L)
        g.reset()
        g.hold(180_000)
        assertEquals(180_000, g.accept(180_000, 50L))
    }

    /**
     * 拖动落针后"加速追赶"的现场复刻（日志 skeuo-log-20261029-230628）。
     *
     * 松手目标 105938；`PcmEngine.endScrub()` 只置 `pendingSeek`，解码线程
     * 350ms 后才真正 `[flac] seek`，这期间后端报的还是"落针前"的 6885。
     * 旧实现把这 6885 当成新锚点，等 106338 到来时被 1.5 倍限速压住，
     * 实际以约 4.5 倍速爬了 32 秒才追上。
     */
    @Test
    fun scrub_release_does_not_fall_back_then_crawl() {
        val g = ProgressGate()
        g.reset(105_938)
        g.hold(105_938)

        // seek 还没执行：界面必须停在目标位置，绝不能闪回 6.9 秒
        assertEquals(105_938, g.accept(6_885, 1_000L))
        assertEquals(105_938, g.accept(6_885, 1_200L))
        assertEquals(105_938, g.accept(6_885, 1_340L))

        // 350ms 后 seek 生效：直接接上，不经过任何限速
        assertEquals(106_338, g.accept(106_338, 1_350L))
        // 之后正常 1x 推进
        assertEquals(106_858, g.accept(106_858, 1_850L))
    }

    /** seek 慢到超过等待时限，之后才到达目标：仍应一次跳到位，而不是重新爬行 */
    @Test
    fun late_seek_arrival_jumps_instead_of_crawling() {
        val g = ProgressGate()
        g.reset(105_938)
        g.hold(105_938)

        // 后端迟迟没动：等待期内一直显示目标
        assertEquals(105_938, g.accept(6_885, 1_000L))
        assertEquals(105_938, g.accept(6_885, 6_000L))
        // 超过等待时限：不再把界面钉在目标上，改为跟随后端真实读数
        val afterTimeout = g.accept(6_885, 12_000L)
        assertEquals("等待超时后应回落到后端真实位置", 6_885, afterTimeout)
        // 正常推进一小段，锚点落在旧位置
        g.accept(7_000, 12_200L)

        // 这时 seek 终于完成：靠"上次目标"识别为合法瞬移，一次跳到位
        assertEquals(106_338, g.accept(106_338, 12_400L))
    }

    /** 没有等待目标时的跑飞仍然要限幅（兜底不能削弱这条） */
    @Test
    fun runaway_without_target_is_still_clamped_after_late_arrival() {
        val g = ProgressGate()
        g.reset(0)
        g.accept(10_000, 0L)
        g.accept(10_200, 200L)
        // 无目标、一秒内暴涨：计数跑飞，按 1.5 倍 + 250ms 收住
        val out = g.accept(70_000, 1_200L)
        assert(out < 70_000) { "跑飞必须被限幅，实际 $out" }
    }

    @Test
    fun held_position_survives_when_no_backend_reports() {
        val g = ProgressGate()
        g.reset()
        g.hold(42_000)
        assertEquals("没有后端读数时，界面应拿到上次位置", 42_000, g.heldMs)
    }
}
