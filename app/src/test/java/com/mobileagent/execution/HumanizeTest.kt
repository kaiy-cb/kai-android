package com.mobileagent.execution

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 拟人化的数值边界：抖动不超过 ±2px（点错元素的概率必须可控）、
 * 延迟在 50~150ms、轨迹端点不动（起手/落点仍由抖动管）、种子固定时结果可复现。
 */
class HumanizeTest {

    @Test
    fun jitterStaysWithinTwoPixels() {
        val random = Random(42)
        repeat(500) {
            val x = Humanize.jitter(540, random)
            assertTrue("抖动不超过 ±2px：$x", x in 538..542)
        }
        // 边界坐标不越界（不会抖到负数）
        repeat(100) {
            assertTrue(Humanize.jitter(0, random) >= 0)
            assertTrue(Humanize.jitter(1, random) >= 0)
        }
    }

    @Test
    fun delayStaysInRange() {
        val random = Random(7)
        repeat(500) {
            val d = Humanize.jitterDelayMs(random)
            assertTrue("延迟在 50~150ms：$d", d in Humanize.DELAY_MIN_MS..Humanize.DELAY_MAX_MS)
        }
    }

    @Test
    fun waypointsKeepEndpointsAndWobbleOffLine() {
        val random = Random(1)
        val points = Humanize.swipeWaypoints(100, 800, 100, 300, steps = 5, random = random)
        assertEquals("step+1 个点", 6, points.size)
        assertEquals(100f to 800f, points.first())
        assertEquals(100f to 300f, points.last())
        points.drop(1).dropLast(1).forEach { (x, y) ->
            val dist = Humanize.distanceToLine(x, y, 100, 800, 100, 300)
            assertTrue("中间点离直线不超过 12px：$dist", dist <= 12.0)
        }
    }

    @Test
    fun waypointsAreDeterministicForSameSeed() {
        val a = Humanize.swipeWaypoints(0, 0, 400, 400, random = Random(9))
        val b = Humanize.swipeWaypoints(0, 0, 400, 400, random = Random(9))
        assertEquals(a, b)
    }

    @Test
    fun durationJitterWithinTenPercent() {
        val random = Random(3)
        repeat(200) {
            val d = Humanize.jitterDurationMs(500, random)
            assertTrue("500ms ±10%% 且落在 50..3000：$d", d in 450..550)
        }
        // 极端时长也被夹到 input swipe 可接受的区间
        assertTrue(Humanize.jitterDurationMs(10, random) >= 50)
        assertTrue(Humanize.jitterDurationMs(10_000, random) <= 3_000)
    }
}
