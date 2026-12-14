package com.skeuo.music.ui

/**
 * 视觉设计 Token。
 *
 * 5.5.0 之前颜色在 [Skin]、动效在 [Motion]，但字号/间距/圆角/高度仍是散值：
 * 9/10.5/11.5/12/12.5/13.5、6/8/10/12/14/18/22、2/8/9/10/11/12/14/18 混用。
 * 这不是“风格”，而是维护者每次凭手感挑一个数；控件一多就会明显不齐。
 *
 * 这里只定义“可复用的尺度”，不强行重排现有页面：
 *  - 新代码、改到的控件优先用 Token；
 *  - 旧代码保持行为，后续随迭代收敛，避免一次大重排引入视觉回归。
 */
internal object Design {

    /** 4dp 基线、8dp 节奏 */
    object Space {
        const val XS = 4f
        const val S = 8f
        const val M = 12f
        const val L = 16f
        const val XL = 24f
        const val XXL = 32f
    }

    /**
     * 圆角五档。真实唱机/仪表盘的倒角是成套的：
     * 小键、卡片、面板、大屏不能各写一个“看起来差不多”的数。
     */
    object Radius {
        const val S = 6f
        const val M = 10f
        const val L = 14f
        const val XL = 18f

        /** 胶囊/圆形，用足够大的值交给 drawRoundRect 裁成半圆 */
        const val PILL = 999f
    }

    /**
     * 字阶。单位是 sp（调用方负责 sp() 换算），不是 dp。
     * 中文正文 14sp、次级 12sp、标题 15/16sp 是这套拟物界面的舒适区；
     * LCD 点阵字单独保留固定尺寸（它是一块“屏幕”，不跟随系统字号）。
     */
    object Type {
        const val CAPTION = 11f
        const val BODY_S = 12f
        const val BODY = 14f
        const val TITLE = 15f
        const val HEADLINE = 20f
        const val DISPLAY = 28f
    }

    /** 抬高/下沉的三档阴影，配合左上光源使用 */
    object Elevation {
        const val E1 = 1f
        const val E2 = 2f
        const val E3 = 3.5f
    }
}
