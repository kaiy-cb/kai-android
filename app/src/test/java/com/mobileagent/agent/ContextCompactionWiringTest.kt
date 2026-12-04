package com.mobileagent.agent

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-11-09 真机 bug：低占用（8%）却反复自动压缩，卡片显示“已用 1048k”。 */
class ContextCompactionWiringTest {

    private fun source(): String = listOf(
        File("src/main/java/com/mobileagent/agent/AgentLoop.kt"),
        File("app/src/main/java/com/mobileagent/agent/AgentLoop.kt"),
    ).firstOrNull { it.isFile }?.readText() ?: error("找不到 AgentLoop.kt")

    @Test
    fun retriesMustNotPassContextWindowAsObservedUsage() {
        // 根因：溢出/配对重试曾调用 rebuild(contextWindow +/- 1)，把“窗口大小”当成
        // “实际已用 token”传给压缩判断（used > 70% 线 → 于是一路压缩、卡片显示 1048k）。
        val src = source()
        assertFalse("不得再把窗口当 used：rebuild(contextWindow + 1)", src.contains("rebuild(contextWindow + 1)"))
        assertFalse("不得再把窗口当 used：rebuild(contextWindow)", src.contains("rebuild(contextWindow)"))
        assertTrue("超限重试仍要保留强制压缩标记", src.contains("flowFlags.contextOverflow = true"))
        assertTrue("配对重试仍要重建历史", src.contains("isToolPairingError(t)"))
    }

    @Test
    fun compactionThresholdIsStillSeventyPercentOfWindow() {
        // 用户要求：只有圆环到 70% 才压缩。82.4k / 1M ≈ 8% 必须不压；735k / 1M ≈ 70% 才压。
        assertFalse(
            ContextBudget.shouldAutoCompact(82_400, 1_048_576, 0.70, autoCompact = true, lastCompactedSize = 0),
        )
        assertTrue(
            ContextBudget.shouldAutoCompact(734_003 + 1, 1_048_576, 0.70, autoCompact = true, lastCompactedSize = 0),
        )
    }

    @Test
    fun overflowPathLearnsRealWindowFromUpstreamError() {
        // 2026-11-20 用户拍板：自配渠道读不到窗口时按兜底跑；上游报超限时把真实上限写进设置。
        // 接线验证：删掉这两处，功能在生产里就不生效（单测全绿也没用）。
        val src = source()
        assertTrue(
            "超出上下文的失败分支必须先尝试从上游报错里读真实窗口",
            src.contains("noteContextLimitFromOverflow("),
        )
        assertTrue(
            "切过渠道后报错可能来自别家，不写盘（避免把 B 家窗口记到 A 家）",
            src.contains("allowLearn = (failover?.switchCount ?: 0) == 0"),
        )
        assertTrue(
            "读到的窗口要落盘到该模型的窗口设置（来源标自动识别）",
            src.contains("contextWindowAuto = true"),
        )
        assertTrue(
            "自动学习不能覆盖用户手动设置的窗口",
            src.contains("isManualWindowSource(source)"),
        )
    }
}
