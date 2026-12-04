package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 上下文压缩口径回归（2026-11-02 用户拍板）：
 * **压缩线 = 当前生效窗口 × 70%**，不再有 80k/92k 绝对硬顶。
 * 1M 窗口 ≈ 70 万才压；中转站 27 万 ≈ 18.9 万才压；用户手动设置的窗口同理。
 */
class ContextBudgetTest {

    private val expert = AgentLevels.spec(AgentLevel.REVERSE, AgentLevel.REVERSE)
    private val standard = AgentLevels.spec(AgentLevel.DEVELOP, AgentLevel.DEVELOP)
    private val fast = AgentLevels.spec(AgentLevel.DAILY, AgentLevel.DAILY)

    @Test
    fun allLevelsUseSeventyPercent() {
        assertEquals(0.70, expert.compactRatio, 1e-9)
        assertEquals(0.70, standard.compactRatio, 1e-9)
        assertEquals(0.70, fast.compactRatio, 1e-9)
    }

    @Test
    fun bigWindowFollowsSeventyPercentNotAbsoluteCap() {
        // 1M 窗口 -> 70 万（旧实现会被 9.2 万硬顶压住）
        assertEquals((1_048_576 * 0.70).toInt(), ContextBudget.thresholdTokens(1_048_576, expert.compactRatio, overflow = false))
        // 中转站常见 27 万 -> 约 18.9 万
        assertEquals((270_000 * 0.70).toInt(), ContextBudget.thresholdTokens(270_000, standard.compactRatio, overflow = false))
        assertTrue(
            "70% 线必须随窗口增长",
            ContextBudget.thresholdTokens(1_048_576, expert.compactRatio, overflow = false) >
                ContextBudget.thresholdTokens(200_000, expert.compactRatio, overflow = false),
        )
    }

    @Test
    fun smallWindowStillSeventyPercent() {
        assertEquals((65_536 * 0.70).toInt(), ContextBudget.thresholdTokens(65_536, expert.compactRatio, overflow = false))
    }

    @Test
    fun overflowEmergencyKeepsSmallCap() {
        // 只有“上游已报超限”的兜底保留 5.2 万硬顶（请求已被拒，尽快压缩恢复）
        assertEquals(52_000, ContextBudget.thresholdTokens(1_048_576, expert.overflowCompactRatio, overflow = true))
        assertEquals(
            (32_000 * expert.overflowCompactRatio).toInt(),
            ContextBudget.thresholdTokens(32_000, expert.overflowCompactRatio, overflow = true),
        )
    }

    @Test
    fun displayLimitMatchesTriggerAndHasFloor() {
        assertEquals((1_048_576 * 0.70).toInt(), ContextBudget.displayLimitTokens(1_048_576, expert.compactRatio))
        assertEquals(
            com.mobileagent.data.repo.HistoryWindow.MIN_BUDGET_TOKENS,
            ContextBudget.displayLimitTokens(1_000, standard.compactRatio),
        )
    }

    @Test
    fun historyBudgetAlsoFollowsWindow() {
        // 历史预算必须同步放开，否则 70% 线永远到不了、历史被静默裁掉
        assertEquals((1_048_576 * 0.70).toInt(), com.mobileagent.data.repo.HistoryWindow.budgetTokens(1_048_576))
        assertEquals((270_000 * 0.70).toInt(), com.mobileagent.data.repo.HistoryWindow.budgetTokens(270_000))
        assertEquals(
            com.mobileagent.data.repo.HistoryWindow.MIN_BUDGET_TOKENS,
            com.mobileagent.data.repo.HistoryWindow.budgetTokens(1_000),
        )
    }

    // ---------- 2026-11-03：用户反馈“圆环 80% 还不自动压缩”的回归测试 ----------

    @Test
    fun eightyPercentTriggersButExactlySeventyDoesNot() {
        assertFalse(ContextBudget.shouldAutoCompact(700_000, 1_000_000, 0.70, autoCompact = true, lastCompactedSize = 0))
        assertTrue(ContextBudget.shouldAutoCompact(800_000, 1_000_000, 0.70, autoCompact = true, lastCompactedSize = 0))
    }

    @Test
    fun autoCompactSwitchOffNeverTriggers() {
        assertFalse(ContextBudget.shouldAutoCompact(900_000, 1_000_000, 0.70, autoCompact = false, lastCompactedSize = 0))
    }

    @Test
    fun oldPreCompactionBaselineWouldBlockEightyPercentButFixedBaselineDoesNot() {
        // 旧 bug：80 万压缩后把“压缩前 80 万”当基线 → 要到 96 万才允许再压（80% 不压的直接原因）。
        assertFalse(ContextBudget.shouldAutoCompact(800_000, 1_000_000, 0.70, true, lastCompactedSize = 800_000))
        // 修复：基线取压缩后的体积（例如 30 万）→ 80 万时允许再次压缩。
        val fixed = ContextBudget.nextCompactionBaseline(
            compacted = true,
            usedBefore = 800_000,
            estimateAfter = 300_000,
        )
        assertEquals(300_000, fixed)
        assertTrue(ContextBudget.shouldAutoCompact(800_000, 1_000_000, 0.70, true, fixed))
    }

    @Test
    fun nextBaselineIsPostCompactionEstimateWhenCompacted() {
        assertEquals(
            250_000,
            ContextBudget.nextCompactionBaseline(compacted = true, usedBefore = 900_000, estimateAfter = 250_000),
        )
        assertEquals(
            900_000,
            ContextBudget.nextCompactionBaseline(compacted = false, usedBefore = 900_000, estimateAfter = 850_000),
        )
    }

    // ---------- 2026-11-04：换到更小窗口模型时「先压缩再回复」 ----------

    @Test
    fun droppedHistoryTriggersPreCompactionBeforeFirstRequest() {
        // 整段历史放不进当前窗口（droppedCount>0）→ 先压缩成摘要，再正常回复
        assertTrue(ContextBudget.shouldPreCompactDroppedHistory(droppedCount = 3, autoCompact = true))
        // 没被裁剪 → 不需要预压缩（历史放得下）
        assertFalse(ContextBudget.shouldPreCompactDroppedHistory(droppedCount = 0, autoCompact = true))
        // 用户关掉「自动压缩」→ 尊重开关，退回“裁剪 + 提示”，不偷偷花一次模型调用
        assertFalse(ContextBudget.shouldPreCompactDroppedHistory(droppedCount = 5, autoCompact = false))
    }

    // ---------- 2026-11-05：界面圆环与压缩判断统一口径（两个用户 bug 的根因） ----------

    @Test
    fun usedTokensTakesLargerOfActualAndEstimate() {
        // 界面显示的是上次实际用量；本地估算更高（上次请求后历史又长了）→ 取估算，不能低估
        assertEquals(90_000, ContextBudget.usedTokens(lastPromptTokens = 80_000, estimatedTokens = 90_000))
        // 估算偏低（本地估算 vs 真实 tokenizer 有偏差）→ 取实际值：
        // 否则会出现「圆环已经 80% 却不压缩」
        assertEquals(80_000, ContextBudget.usedTokens(lastPromptTokens = 80_000, estimatedTokens = 60_000))
        assertEquals(80_000, ContextBudget.usedTokens(lastPromptTokens = 80_000, estimatedTokens = 0))
    }

    @Test
    fun usedTokensFallsBackToEstimateWhenActualInvalidated() {
        // 压缩后旧的实际用量作废（调用方传 null）→ 用压缩后的估算，圆环必须降下来
        assertEquals(12_000, ContextBudget.usedTokens(lastPromptTokens = null, estimatedTokens = 12_000))
    }

    @Test
    fun usedTokensNeverNegative() {
        assertEquals(0, ContextBudget.usedTokens(lastPromptTokens = null, estimatedTokens = -5))
        assertEquals(0, ContextBudget.usedTokens(lastPromptTokens = -1, estimatedTokens = 0))
    }
}
