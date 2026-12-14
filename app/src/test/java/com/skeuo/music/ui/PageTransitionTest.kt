package com.skeuo.music.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 切页时的位移复位。
 *
 * 回归 5.0-alpha1 的真实问题：在「我的」左滑拖到一半改用底部 Tab 切走，
 * 旧页只是变 GONE，`translationX` 还留着拖动量；下次切回来整页向左偏，
 * 列表左边缘被裁掉（截图里封面只剩一半）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h800dp-xhdpi")
class PageTransitionTest {

    @Test
    fun tabSwitchClearsLeftoverSwipeOffset() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        act.show(3)
        val profile = act.page(3)

        // 模拟"左滑到一半"：拖动过程写在页面 View 上的位移
        profile.translationX = -190f
        profile.alpha = 0.6f

        act.show(5)     // 进设置
        act.show(3)     // 用底部 Tab 切回「我的」

        assertEquals("切回后必须回到原位", 0f, profile.translationX, 0.01f)
        assertEquals("透明度也要复位", 1f, profile.alpha, 0.01f)
    }

    @Test
    fun hidingPageAlsoResetsOffset() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        act.show(3)
        val profile = act.page(3)
        profile.translationX = -120f

        act.show(5)

        // 隐藏时立刻归位，避免"看不见的页面还在动画里继续改位移"
        assertEquals(0f, profile.translationX, 0.01f)
    }

    @Test
    fun tabAnimationLeavesPageAtRestPosition() {
        val act = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        act.show(0)
        act.showAnimated(1)
        // 动画刚开始时页面还没归位，这里只确认不会抛异常且页面已可见
        assertEquals(android.view.View.VISIBLE, act.page(1).visibility)

        // 直接把动画跑完（Robolectric 的 Choreographer 手动推进）
        org.robolectric.shadows.ShadowLooper.idleMainLooper(1, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals(0f, act.page(1).translationX, 1f)
    }
}
