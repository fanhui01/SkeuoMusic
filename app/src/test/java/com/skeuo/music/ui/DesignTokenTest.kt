package com.skeuo.music.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Design Token 回归：尺度是成套的，不是每次凭手感挑一个数。
 *
 * 这里只做纯数值约束，不启动 Robolectric、不渲染：
 *  - 每组档位严格递增（同时保证无重复），PILL 是裁切哨兵，不参与大小排序；
 *  - 锁定 4dp 基线、圆角与字阶的关键值，防止调整控件时悄悄漂移。
 */
class DesignTokenTest {

    /** 严格递增即意味着组内没有重复档位 */
    private fun assertStrictlyIncreasing(name: String, vararg values: Float) {
        for (i in 1 until values.size) {
            assertTrue(
                "$name 必须严格递增：${values[i - 1]} 之后不应是 ${values[i]}",
                values[i] > values[i - 1]
            )
        }
    }

    private fun assertValues(name: String, expected: FloatArray, actual: FloatArray) {
        assertEquals("$name 档位数", expected.size, actual.size)
        for (i in expected.indices) {
            assertEquals("$name 第 ${i + 1} 档", expected[i], actual[i], 0f)
        }
    }

    @Test
    fun space_is_strictly_increasing() {
        assertStrictlyIncreasing(
            "Space",
            Design.Space.XS,
            Design.Space.S,
            Design.Space.M,
            Design.Space.L,
            Design.Space.XL,
            Design.Space.XXL
        )
    }

    @Test
    fun radius_is_strictly_increasing() {
        assertStrictlyIncreasing(
            "Radius",
            Design.Radius.S,
            Design.Radius.M,
            Design.Radius.L,
            Design.Radius.XL
        )
    }

    @Test
    fun type_is_strictly_increasing() {
        assertStrictlyIncreasing(
            "Type",
            Design.Type.CAPTION,
            Design.Type.BODY_S,
            Design.Type.BODY,
            Design.Type.TITLE,
            Design.Type.HEADLINE,
            Design.Type.DISPLAY
        )
    }

    @Test
    fun elevation_is_strictly_increasing() {
        assertStrictlyIncreasing(
            "Elevation",
            Design.Elevation.E1,
            Design.Elevation.E2,
            Design.Elevation.E3
        )
    }

    @Test
    fun key_values_match_4dp_baseline_and_type_ramp() {
        assertValues(
            "Space",
            floatArrayOf(4f, 8f, 12f, 16f, 24f),
            floatArrayOf(
                Design.Space.XS,
                Design.Space.S,
                Design.Space.M,
                Design.Space.L,
                Design.Space.XL
            )
        )
        assertValues(
            "Radius",
            floatArrayOf(6f, 10f, 14f, 18f),
            floatArrayOf(
                Design.Radius.S,
                Design.Radius.M,
                Design.Radius.L,
                Design.Radius.XL
            )
        )
        assertValues(
            "Type",
            floatArrayOf(11f, 12f, 14f, 15f, 20f, 28f),
            floatArrayOf(
                Design.Type.CAPTION,
                Design.Type.BODY_S,
                Design.Type.BODY,
                Design.Type.TITLE,
                Design.Type.HEADLINE,
                Design.Type.DISPLAY
            )
        )
    }

    @Test
    fun pill_is_a_sentinel_above_every_regular_radius() {
        assertTrue(
            "PILL 必须大于所有常规圆角，drawRoundRect 才能裁成胶囊",
            Design.Radius.PILL > Design.Radius.XL
        )
        assertTrue(
            "PILL 不应与常规圆角档位重合",
            Design.Radius.PILL != Design.Radius.S &&
                Design.Radius.PILL != Design.Radius.M &&
                Design.Radius.PILL != Design.Radius.L &&
                Design.Radius.PILL != Design.Radius.XL
        )
    }
}
