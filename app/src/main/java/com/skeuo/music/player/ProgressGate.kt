package com.skeuo.music.player

import kotlin.math.abs

/**
 * 播放进度的"看门人"：限幅 + 保位 + 等待 seek 生效。
 *
 * 解决三类真实发生过的问题：
 *
 * 1. **计数跑飞**：某些 USB 直出/固件异常时输出端上报的已播帧数会几倍速暴涨，
 *    界面就跟着跳秒。这里把"播放中"的推进速度限制在 1.5 倍实时以内。
 *
 * 2. **重建输出后进度归零**（本文件存在的直接原因）：
 *    中途打开 DAC 独占时，播放内核要先拆掉旧输出再建新输出，这中间 `pcm`/`mp`
 *    都不存在——旧代码此时 `position` 读到 0，界面和歌词立刻跳回 00:00；
 *    更糟的是限幅器把 0 当成了新锚点，等新通道报回真实位置（比如 02:13）时
 *    又被"1.5 倍速"死死压住，要爬一两分钟才追上，看起来就是永久重置。
 *
 *    现在分两步治：重建期间用 [hold] 保存的上次位置顶上（绝不返回 0）；
 *    万一后端真的从头计数，[accept] 识别到"大幅后退"就重新锚定，而不是限幅。
 *
 * 3. **拖动落针后"加速追赶"**（v6.1，见 `docs/HISTORY.md`）：
 *    seek 是**异步**的——`PcmEngine.endScrub()` 只置 `pendingSeek`，真正
 *    `[flac] seek` 由解码线程稍后执行（实测 350ms）。这 350ms 里后端报的还是
 *    "落针前"的旧位置，而旧实现在 `anchorMs < 0` 时会把这个旧值当成新锚点：
 *
 *    ```
 *    松手 → 目标 105938
 *    后端仍在     6885   ← 被当成新锚点
 *    seek 完成   106338   ← 差值 9.7 万毫秒，触发 1.5 倍限速
 *    → 以约 4.5 倍速爬了 32 秒才追上（日志 skeuo-log-20261029-230628）
 *    ```
 *
 *    而且这个平滑让歌词层的"跳变 >1500ms 就吸附"永远触发不到——每帧只前进
 *    几百毫秒。所以必须在**位置源头**解决：[reset] 带上期望位置，后端没跳到
 *    目标之前一律返回目标值，不建立锚点；一旦到达就直接接上，不再限速。
 */
class ProgressGate {

    private var anchorMs = -1
    private var anchorAtMs = 0L

    /** 后端不可用期间对外顶替的位置（上次已知进度） */
    var heldMs: Int = 0
        private set

    val hasAnchor: Boolean get() = anchorMs >= 0

    /** 正在等待后端跳过去的目标位置；-1 = 没有等待中的跳转 */
    private var expectMs = -1
    private var expectAtMs = 0L

    /** 上一次要求跳转的目标。超时后才到达目标时靠它识别"这是合法瞬移" */
    private var lastTargetMs = -1

    /**
     * seek / 换歌 / 换输出后调用：下一次读数重新建立锚点。
     *
     * @param expected 期望后端跳到的位置（毫秒）。传 >= 0 表示"我在等一次跳转"，
     *                 后端读数没到这个位置之前，[accept] 一律返回它，
     *                 绝不回落到跳转前的旧值。
     */
    fun reset(expected: Int = -1) {
        anchorMs = -1
        anchorAtMs = 0L
        expectMs = if (expected >= 0) expected else -1
        expectAtMs = 0L
        if (expected >= 0) lastTargetMs = expected
    }

    /** 记下"当前应该在的位置"，重建输出期间 [accept] 不参与时用它顶上 */
    fun hold(ms: Int) {
        heldMs = if (ms < 0) 0 else ms
    }

    /**
     * 送入后端读数，返回可以给界面显示的位置。
     *
     * @param ms 后端（PCM 通道 / MediaPlayer）报告的毫秒数
     * @param nowMs 单调时钟（uptimeMillis）
     */
    fun accept(ms: Int, nowMs: Long): Int {
        val v = if (ms < 0) 0 else ms

        // ① 等 seek 生效：后端还在旧位置 → 继续显示目标，不建立锚点
        if (expectMs >= 0) {
            if (expectAtMs == 0L) expectAtMs = nowMs
            // 只等"后端还没走到目标"这一种情况。后端读数反而超过目标一大截
            // （换歌后从断点续播、目标值算错等）时不该干等，直接跟随真实读数。
            val stillOld = v < expectMs - JUMP_TOLERANCE_MS
            if (stillOld && nowMs - expectAtMs < EXPECT_TIMEOUT_MS) {
                heldMs = expectMs
                return heldMs
            }
            // 到达目标，或等太久（seek 可能失败了）：恢复正常跟随
            expectMs = -1
            expectAtMs = 0L
        }

        if (anchorMs < 0) {
            anchor(v, nowMs)
            return v
        }
        val dt = nowMs - anchorAtMs
        if (dt <= 0L) return anchorMs

        // 大幅后退：不是用户在 seek（那会先 reset），只能是后端换了/从头计数
        if (v < anchorMs - BACK_TOLERANCE_MS) {
            anchor(v, nowMs)
            return v
        }

        val budget = (dt * MAX_RATE).toInt() + SLACK_MS
        val delta = v - anchorMs
        if (delta <= budget) {
            anchor(v, nowMs)
            return v
        }
        // 后端跳到了我们预定的那个目标（包括"等超时之后才到"）：合法瞬移，
        // 直接接上。没这个兜底，seek 慢于 EXPECT_TIMEOUT_MS 时又会退化成爬行。
        if (lastTargetMs >= 0 && abs(v - lastTargetMs) <= JUMP_TOLERANCE_MS) {
            lastTargetMs = -1
            anchor(v, nowMs)
            return v
        }
        val out = anchorMs + budget
        anchor(out, nowMs)
        return out
    }

    private fun anchor(ms: Int, nowMs: Long) {
        anchorMs = ms
        anchorAtMs = nowMs
        heldMs = ms
    }

    companion object {
        /** 允许的最大推进倍率（正常 1.0） */
        const val MAX_RATE = 1.5f

        /** 每个采样窗口额外放宽的毫秒数 */
        const val SLACK_MS = 250

        /** 后退超过这个值就认为后端重建过 */
        const val BACK_TOLERANCE_MS = 1500

        /** 后端读数与目标的差小于这个值，就认为已经跳到位了 */
        const val JUMP_TOLERANCE_MS = 2000

        /** 等 seek 生效的最长时间；超时后就跟着后端真实读数走，别把界面钉死 */
        const val EXPECT_TIMEOUT_MS = 10_000L
    }
}
