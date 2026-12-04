package com.mobileagent.agent.token

import com.mobileagent.util.TokenEstimator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ContextPressureTracker] 的行为锁定（DSH TokenMeter 接线的核心状态机）。
 *
 * 这个类承担"真值锚点 + 增量累计"的唯一职责，主循环只调用它；如果这里算错，
 * 界面会显示错误的"预计下一次"，但**不会**影响压缩/发送（那是 ContextBudget 的事），
 * 所以测试重点是：锚点前移、增量只加不减语义、压缩作废、溢出安全。
 */
class ContextPressureTrackerTest {

    @Test
    fun noUsageMeansNoProjection() {
        val tracker = ContextPressureTracker()
        // 没有真实 usage 就没有锚点：pressure/projected 都必须是 null，不能瞎猜一个数。
        val snapshot = tracker.snapshot(contextWindow = 128_000)
        assertNull(snapshot.pressureTokens)
        assertNull(snapshot.projectedTokens)
        assertEquals(128_000, snapshot.contextWindow ?: 0)
        assertFalse(tracker.hasAnchor())
    }

    @Test
    fun usageBecomesAnchorAndProjectionStartsAtPressure() {
        val tracker = ContextPressureTracker()
        tracker.onUsage(promptTokens = 10_000, completionTokens = 500, cachedTokens = 9_000)
        val snapshot = tracker.snapshot(contextWindow = 64_000)
        assertEquals(10_000, snapshot.pressureTokens)
        // 刚拿到 usage 时还没有新增内容：projected == pressure。
        assertEquals(10_000, snapshot.projectedTokens)
        assertTrue(tracker.hasAnchor())
    }

    @Test
    fun addedTextGrowsProjectionButNotPressure() {
        val tracker = ContextPressureTracker()
        tracker.onUsage(promptTokens = 10_000)
        // 工具结果 400 个汉字 ≈ 400 token + 4 固定开销；只影响 projected，不影响真值 pressure。
        tracker.addText("汉".repeat(400))
        val expectedDelta = TokenEstimator.estimate("汉".repeat(400)) + 4
        assertEquals(expectedDelta, tracker.deltaTokens())
        val snapshot = tracker.snapshot(contextWindow = 64_000)
        assertEquals(10_000, snapshot.pressureTokens)
        assertEquals(10_000 + expectedDelta, snapshot.projectedTokens)
    }

    @Test
    fun newUsageMovesAnchorAndResetsDelta() {
        val tracker = ContextPressureTracker()
        tracker.onUsage(promptTokens = 10_000)
        tracker.addText("x".repeat(4_000)) // ASCII ≈ 1000 token
        val grown = tracker.snapshot(contextWindow = 64_000).projectedTokens!!
        assertTrue("增量应该已经出现", grown > 10_000)

        // 下一次真实请求返回更大的 prompt：锚点前移，旧增量清零（不能重复累加到新锚点上）。
        tracker.onUsage(promptTokens = grown)
        assertEquals(0, tracker.deltaTokens())
        assertEquals(grown, tracker.snapshot(contextWindow = 64_000).projectedTokens ?: -1)
    }

    @Test
    fun compactionDropsAnchorSoProjectionGoesUnknown() {
        val tracker = ContextPressureTracker()
        tracker.onUsage(promptTokens = 90_000)
        tracker.addText("汉".repeat(5_000))
        assertTrue(tracker.hasAnchor())

        // 压缩后历史换成摘要+尾窗，旧 usage 已不代表当前上下文：投影必须立刻变成"未知"，
        // 界面改用压缩后的估算（与圆环口径一致，避免"压缩完还是 100%"）。
        tracker.onCompacted()
        assertFalse(tracker.hasAnchor())
        assertEquals(0, tracker.deltaTokens())
        val snapshot = tracker.snapshot(contextWindow = 64_000)
        assertNull(snapshot.pressureTokens)
        assertNull(snapshot.projectedTokens)
    }

    @Test
    fun negativeOrEmptyGrowthIsIgnored() {
        val tracker = ContextPressureTracker()
        tracker.onUsage(promptTokens = 1_000)
        tracker.addText(null)
        tracker.addText("")
        tracker.addTokens(-5)
        assertEquals(0, tracker.deltaTokens())
        assertEquals(1_000, tracker.snapshot(contextWindow = 64_000).projectedTokens ?: -1)
    }

    @Test
    fun hugeGrowthSaturatesInsteadOfOverflowingNegative() {
        val tracker = ContextPressureTracker()
        tracker.onUsage(promptTokens = 100)
        // 极端输入（超大工具输出被估算成天文数字）不能让 Int 回绕成负数，
        // 否则界面会出现"上下文 -2147483648"这种吓人的假数字。
        tracker.addTokens(Int.MAX_VALUE)
        tracker.addTokens(Int.MAX_VALUE)
        assertEquals(Int.MAX_VALUE, tracker.deltaTokens())
        assertEquals(Int.MAX_VALUE, tracker.snapshot(contextWindow = 64_000).projectedTokens ?: -1)
    }

    @Test
    fun unknownWindowStillReportsTokens() {
        val tracker = ContextPressureTracker()
        tracker.onUsage(promptTokens = 1_234)
        val snapshot = tracker.snapshot(contextWindow = 0)
        assertEquals(1_234, snapshot.pressureTokens)
        // 窗口未知时 TokenMeter 归一为 null，但压力值本身仍然可展示。
        assertNull(snapshot.contextWindow)
    }
}
