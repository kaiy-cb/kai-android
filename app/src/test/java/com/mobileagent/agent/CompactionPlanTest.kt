package com.mobileagent.agent

import com.mobileagent.data.db.MessageRole
import com.mobileagent.util.TokenEstimator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-11-05 用户反馈两个 bug 的压缩计划回归：
 *
 * 1) **「到 100% 触发压缩后占用还是 100%」**：旧实现保留区按**固定 12 条**，
 *    而且 `size <= keepTail + 2`（≈14 条）时直接拒绝压缩。满上下文如果只有几条超大
 *    工具输出/长回复，压缩要么被拒绝、要么保留区仍堆着几十 K token → 体积几乎不降。
 *    现在：保留区按 **token 预算**（窗口 12%，有上下限），只要求 ≥2 条可压缩消息。
 *
 * 2) **摘要正文无上限**：模型偶尔复述历史，"摘要比原文还长"，压缩白做。
 */
class CompactionPlanTest {

    @Test
    fun tailBudgetFollowsWindowWithFloorAndCap() {
        assertEquals(KEEP_TAIL_BUDGET_UNKNOWN_WINDOW, keepTailTokenBudget(0))
        assertEquals((128 * 1024 * KEEP_TAIL_BUDGET_RATIO).toInt(), keepTailTokenBudget(128 * 1024))
        // 1M 窗口不能按 12% 留 12 万 token 的尾窗（压缩完还是很大）
        assertEquals(KEEP_TAIL_BUDGET_MAX_TOKENS, keepTailTokenBudget(1_048_576))
        // 小窗口也不能留太少，否则模型接不上"刚刚在做什么"
        assertEquals(KEEP_TAIL_BUDGET_MIN_TOKENS, keepTailTokenBudget(4_000))
    }

    @Test
    fun keepTailCountStopsAtTokenBudget() {
        // 尾部 3 条都很大：预算只够留最近 1 条
        assertEquals(
            1,
            compactionKeepTailCount(
                costs = listOf(30_000, 20_000, 12_000),
                tailBudget = 15_000,
                minKeep = 1,
                maxKeep = 12,
            ),
        )
        // 尾部都很小：留满 maxKeep 条为止
        assertEquals(
            12,
            compactionKeepTailCount(
                costs = List(20) { 100 },
                tailBudget = 15_000,
                minKeep = 1,
                maxKeep = 12,
            ),
        )
    }

    @Test
    fun keepTailCountNeverDropsBelowMinimum() {
        // 预算连一条都放不下，也必须留最少 1 条原文（否则模型完全不知道刚刚在做什么）
        assertEquals(
            KEEP_TAIL_MIN_MESSAGES,
            compactionKeepTailCount(
                costs = listOf(100_000),
                tailBudget = 1_000,
                minKeep = KEEP_TAIL_MIN_MESSAGES,
                maxKeep = 12,
            ),
        )
    }

    @Test
    fun fewHugeMessagesAtFullContextCanBeCompacted() {
        // 场景：10 条消息里塞了 4 条 12k token 的工具输出（≈ 满上下文）。
        // 旧实现 10 <= 12 + 2 → 直接拒绝压缩（用户看到"压缩完还是 100%"）。
        val roles = listOf(
            MessageRole.USER, MessageRole.ASSISTANT, MessageRole.TOOL,
            MessageRole.ASSISTANT, MessageRole.TOOL,
            MessageRole.ASSISTANT, MessageRole.TOOL,
            MessageRole.ASSISTANT, MessageRole.TOOL,
            MessageRole.USER,
        )
        val costs = listOf(2_000, 6_000, 12_000, 6_000, 12_000, 6_000, 12_000, 6_000, 12_000, 2_000)
        val plan = planCompaction(roles, costs, contextWindow = 65_536, maxKeep = 12)
        // 压缩必须把体积显著压下来（旧“固定留 12 条”几乎全留）
        assertTrue("保留区必须显著变小: keep=${plan.keepTokens}", plan.keepTokens < costs.sum() / 2)
        assertTrue("必须至少压掉 2 条", plan.summariseCount >= 2)
        assertEquals(roles.size, plan.summariseCount + plan.keepCount)
    }

    @Test
    fun cutoffNeverStartsOnHugeToolResult() {
        // 最后一条是超大工具结果：保留区不能以孤立 tool 结果开头（上游 400），回溯到 assistant
        val roles = listOf(
            MessageRole.USER, MessageRole.ASSISTANT, MessageRole.TOOL,
            MessageRole.ASSISTANT, MessageRole.TOOL,
        )
        val costs = listOf(2_000, 5_000, 12_000, 5_000, 12_000)
        val plan = planCompaction(roles, costs, contextWindow = 65_536, maxKeep = 12)
        assertEquals(MessageRole.ASSISTANT, roles[plan.keepStart])
        assertTrue("工具调用与结果必须成对留在保留区", plan.keepCount >= 2)
    }

    @Test
    fun planAlwaysLeavesSomethingToSummarise() {
        // 消息都很短、预算足够时也不能“全留”（否则压缩不做事）：至少 1 条进摘要
        val roles = List(20) { if (it % 2 == 0) MessageRole.USER else MessageRole.ASSISTANT }
        val costs = List(20) { 10 }
        val plan = planCompaction(roles, costs, contextWindow = 1_048_576, maxKeep = 12)
        assertTrue(plan.summariseCount >= 1)
        assertEquals(roles.size, plan.summariseCount + plan.keepCount)
    }

    @Test(expected = IllegalArgumentException::class)
    fun planRejectsSingleMessage() {
        // 只有 1 条消息时无压缩空间（1 条进摘要、1 条留原文）
        planCompaction(listOf(MessageRole.USER), listOf(100_000), contextWindow = 65_536, maxKeep = 12)
    }

    @Test
    fun summaryIsBoundedButKeepsHeadAndTail() {
        val short = "目标：修 bug。下一步：跑测试。"
        assertEquals(short, boundCompactionSummary(short))

        val huge = "开头目标" + "很长的过程描述".repeat(2_000) + "结尾下一步"
        val bounded = boundCompactionSummary(huge)
        assertTrue(
            "摘要正文必须有 token 上限: ${TokenEstimator.estimate(bounded)}",
            TokenEstimator.estimate(bounded) <= MAX_SUMMARY_TOKENS + 100,
        )
        assertTrue(bounded.startsWith("开头目标"))
        assertTrue("必须保留结尾（最新进展/下一步）", bounded.endsWith("结尾下一步"))
        assertTrue("必须明确告知中间被截断", bounded.contains("省略"))
    }

    @Test
    fun compactionNoticeCarriesDurableMarkerPrefix() {
        // 这条提示是“上次请求用量已作废”的持久标记，前缀变化会让 stale 判断失效
        val text = CompactionNotice.text(summarisedCount = 5, keptCount = 3)
        assertTrue(text.startsWith(CompactionNotice.PREFIX))
        assertTrue(text.contains("5 条"))
        assertTrue(text.contains("3 条"))
    }
}
