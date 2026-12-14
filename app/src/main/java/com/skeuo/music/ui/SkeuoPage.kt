package com.skeuo.music.ui

/** 单 Activity 内的页面生命周期回调：切走时停动画/停轮询，省电 */
interface SkeuoPage {
    fun onShow()
    fun onHide()

    /** 页面自行消费返回键（如歌单详情返回列表） */
    fun onBack(): Boolean = false

    /**
     * 屏幕方向 / 尺寸变了（横竖屏切换、平板分屏、折叠屏展开）。
     *
     * Activity 没重建（manifest 里声明了 configChanges），所以需要主动通知页面重排。
     * 默认什么都不做：列表类页面靠 limitContentWidth 限宽就够了。
     */
    fun onConfigChanged() { }
}
