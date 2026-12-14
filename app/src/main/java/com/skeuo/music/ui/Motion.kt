package com.skeuo.music.ui

import android.provider.Settings
import android.view.View
import android.view.animation.PathInterpolator
import com.skeuo.music.App

/**
 * 全局动效规格。
 *
 * 之前每个控件各写各的时长（130/170/180/210/250ms）与曲线，快慢不一会显得"东一块西一块"。
 * 这里把节奏收敛成三档：点按反馈最短、常规位移居中、页面进场稍长，曲线统一用
 * "快出慢收"的标准减速曲线；回弹单独一条带轻微过冲的曲线，只用于松手复位。
 */
internal object Motion {

    /** 按下反馈：必须比感知阈值短，否则会觉得"黏手" */
    const val TAP = 80L

    /** 常规位移动画（按压回弹、淡入淡出） */
    const val FAST = 150L

    /** 页面进场 / 内容切换 */
    const val BASE = 210L

    /** 抽屉式大位移（详情、面板） */
    const val SLOW = 260L

    /** 快出慢收：起步就快，尾巴稳住，拟物界面里最不容易看出"动画感" */
    val STANDARD = PathInterpolator(0.2f, 0f, 0f, 1f)

    /** 松手回弹：轻微过冲再落位，给金属键一点"弹回来"的手感 */
    val SETTLE = PathInterpolator(0.22f, 1.15f, 0.36f, 1f)

    /** 减速：用于从静止加速的进场 */
    val DECELERATE = PathInterpolator(0f, 0.55f, 0.15f, 1f)

    /**
     * 系统是否关闭了动画。
     *
     * 读 `ANIMATOR_DURATION_SCALE`：0（或异常负值）代表用户开了"移除动画"或开发者选项里
     * 把动画缩放调到了关闭。每次调用都重新读——系统设置随时会变，短缓存反而会让用户
     * 改完设置后还要再等一会儿才生效；单次读取走的是系统缓存，开销可以忽略。
     * 读取失败（例如进程早期 App.ctx 尚未初始化）按"未关闭"处理，动画照常播放。
     */
    fun isReduced(): Boolean {
        val scale = try {
            Settings.Global.getFloat(
                App.ctx.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE
            )
        } catch (t: Throwable) {
            1f
        }
        return scale <= 0f
    }

    /** 按系统动画开关裁定时长：reduce 时为 0，否则原样返回，调用方无需分支 */
    fun duration(base: Long): Long = if (isReduced()) 0L else base

    /**
     * 按压态。只动 scale（不影响布局），幅度控制在 4% 以内，
     * 远看是"金属被按下去一点"，而不是整个控件在跳。
     */
    fun press(v: View, down: Boolean, amount: Float = 0.962f) {
        v.animate().cancel()
        val s = if (down) amount else 1f
        if (isReduced()) {
            // 直接给终态：按下仍然有"陷下去"的静态反馈，只是没有过渡
            v.scaleX = s
            v.scaleY = s
            return
        }
        v.animate()
            .scaleX(s)
            .scaleY(s)
            .setDuration(if (down) TAP else FAST)
            .setInterpolator(if (down) STANDARD else SETTLE)
            .start()
    }

    /** 进场：淡入 + 从指定方向轻微推入 */
    fun enter(v: View, dxDp: Float, duration: Long = BASE) {
        v.animate().cancel()
        if (isReduced()) {
            v.alpha = 1f
            v.translationX = 0f
            return
        }
        v.alpha = 0f
        v.translationX = v.resources.displayMetrics.density * dxDp
        v.animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration(duration)
            .setInterpolator(DECELERATE)
            .start()
    }

    /**
     * 统一触觉反馈。
     *
     * 之前只有金属按钮和 Tab 会震，标题栏的返回 / 动作键是"哑"的 —— 同一套外观
     * 却有不同手感。所有自绘的可点控件都走这里，保证一致性；失败静默（部分 ROM 关掉了震动）。
     */
    fun tick(v: View) {
        try {
            v.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        } catch (t: Throwable) {
        }
    }

    /** 选中态弹一下：0.92 → 1，只用于图标这类小元素 */
    fun pop(v: View) {
        v.animate().cancel()
        if (isReduced()) {
            v.scaleX = 1f
            v.scaleY = 1f
            return
        }
        v.scaleX = 0.92f
        v.scaleY = 0.92f
        v.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(BASE)
            .setInterpolator(SETTLE)
            .start()
    }
}
