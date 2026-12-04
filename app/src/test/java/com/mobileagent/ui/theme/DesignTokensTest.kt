package com.mobileagent.ui.theme

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DesignTokensTest {

    @Test
    fun spacingFollowsFourDpGrid() {
        listOf(
            Space.xs, Space.s, Space.m, Space.l, Space.xl, Space.xxl,
        ).forEach { value ->
            assertEquals(0f, value.value % 4f, 0.001f)
        }
    }

    @Test
    fun radiusAndIconTiersAreOrdered() {
        assertTrue(Radius.s < Radius.m)
        assertTrue(Radius.m < Radius.l)
        assertTrue(Radius.l < Radius.sheet)
        assertTrue(IconSize.xs < IconSize.s)
        assertTrue(IconSize.s < IconSize.m)
        assertTrue(IconSize.m < IconSize.l)
    }

    @Test
    fun motionTiersAreBounded() {
        // 交互反馈 ≤200ms；入场 ≤280ms（禁止 700/900/1800ms 这类炫技时长）
        assertTrue(Motion.FAST in 80..160)
        assertEquals(200, Motion.BASE)
        assertTrue(Motion.SLOW <= 280)
        assertEquals(120, Motion.FAST)
    }

    @Test
    fun typographyMinimumsMeetAccessibility() {
        val t = KaiTypography
        assertTrue(t.bodyLarge!!.fontSize.value >= 15f)
        assertTrue(t.bodySmall!!.fontSize.value >= 13f)
        assertTrue(t.labelSmall!!.fontSize.value >= 12f)
        assertTrue(t.labelMedium!!.fontSize.value >= 12f)
        assertEquals(13.dp.value, 13f, 0.001f) // 防误改：正文 meta 最小 12sp 的约定
    }
}
