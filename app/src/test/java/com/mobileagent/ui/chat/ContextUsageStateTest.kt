package com.mobileagent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 2026-11-05 用户反馈两个 bug 的界面口径回归：
 * 圆环显示的「上下文占用」必须同时满足：
 *  - 有仍然有效的**上次请求实际用量**时，不能比它更乐观（否则「圆环 80% 却不压缩」）；
 *  - 压缩把它作废后（传 null）必须改用压缩后的估算（否则「压缩完还是 100%」）。
 */
class ContextUsageStateTest {

    private fun state(last: Int?, estimate: Int, window: Int = 100_000): ContextUsageState =
        ContextUsageState(
            lastPromptTokens = last,
            estimatedTokens = estimate,
            contextWindow = window,
            messageCount = 12,
            hasSummary = false,
        )

    @Test
    fun usedTakesLargerOfActualAndEstimate() {
        // 上次请求实际 80k，但之后历史又长到 90k → 取估算，不能低估
        assertEquals(90_000, state(last = 80_000, estimate = 90_000).used)
        // 本地估算偏低 → 取实际值，保证「圆环到 70% 就会压缩」
        assertEquals(80_000, state(last = 80_000, estimate = 60_000).used)
    }

    @Test
    fun usedFallsBackToFreshEstimateAfterCompaction() {
        // 压缩后旧实际值被置空 → 用压缩后的估算，圆环从 100% 明显回落
        val compacted = state(last = null, estimate = 12_000, window = 100_000)
        assertEquals(12_000, compacted.used)
        assertEquals(0.12f, compacted.ratio, 1e-6f)
    }

    @Test
    fun ratioIsSafeWhenWindowUnknown() {
        assertEquals(0f, state(last = 1_000, estimate = 0, window = 0).ratio, 1e-6f)
    }

    /**
     * 2026-11-07 DSH TokenMeter 接线：运行层的"预计下一次"投影必须参与占用显示。
     *
     * 为什么：任务跑着时 `estimatedTokens` 是上次切会话/刷新时的旧快照，而 projected 是
     * "上次实测 + 本轮新增"的实时估值。不把它算进来，用户会在长任务里看到上下文百分比
     * 一动不动，等下一次真实请求又突然跳一大截。
     */
    @Test
    fun projectedTokensRaiseUsedWhileRunning() {
        val running = ContextUsageState(
            lastPromptTokens = 20_000,
            estimatedTokens = 18_000,
            contextWindow = 100_000,
            messageCount = 30,
            hasSummary = false,
            projectedTokens = 50_000,
        )
        assertEquals(50_000, running.used)
        assertEquals(0.5f, running.ratio, 1e-6f)
    }

    @Test
    fun nullProjectionFallsBackToExistingUsedSemantics() {
        // 投影为 null（本轮没有真实锚点/刚压缩完）时，行为必须与接入前完全一致。
        val idle = ContextUsageState(
            lastPromptTokens = 80_000,
            estimatedTokens = 60_000,
            contextWindow = 100_000,
            messageCount = 12,
            hasSummary = false,
            projectedTokens = null,
        )
        assertEquals(80_000, idle.used)
    }
}
