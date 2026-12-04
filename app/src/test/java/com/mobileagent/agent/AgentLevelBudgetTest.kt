package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 成本修复（2026-11-08）：开发/逆向档的单步工具结果预算收紧。
 *
 * 真机证据：文件分析任务 165.3s / 输入 81.2k，子代理任务 213.4s / 输入 122k ——
 * 工具结果进历史后**每步重发**，单步聚合预算越大，长任务越贵。
 * 数值在此钉死，防止以后悄悄放大回去（`AgentLevelsTest` 只锁了日常档 900/7,000）。
 */
class AgentLevelBudgetTest {

    @Test
    fun `develop step tool budget is tightened`() {
        val spec = AgentLevels.spec(AgentLevel.DEVELOP, AgentLevel.DEVELOP)
        assertEquals(1_600, spec.toolSliceChars)
        assertEquals(16_000, spec.stepToolBudgetChars)
    }

    @Test
    fun `reverse keeps a higher but tightened budget`() {
        val spec = AgentLevels.spec(AgentLevel.REVERSE, AgentLevel.REVERSE)
        assertEquals(1_800, spec.toolSliceChars)
        assertEquals(20_000, spec.stepToolBudgetChars)
        assertTrue(
            "逆向档取证链条更长，预算应高于开发档",
            spec.stepToolBudgetChars > 16_000,
        )
    }

    @Test
    fun `daily budget is untouched`() {
        val spec = AgentLevels.spec(AgentLevel.DAILY, AgentLevel.DAILY)
        assertEquals(900, spec.toolSliceChars)
        assertEquals(7_000, spec.stepToolBudgetChars)
    }

    @Test
    fun `auto resolved to develop uses the tightened budget`() {
        val spec = AgentLevels.resolve(AgentLevel.AUTO, "用子代理并行调研三个方案")
        assertEquals(AgentLevel.DEVELOP, spec.effective)
        assertEquals(16_000, spec.stepToolBudgetChars)
    }

    @Test
    fun `stage prompt budget scales with context window`() {
        // 2026-11-08 晚真机 bug：固定 40k/4 步会让正常长任务每 4 步被强制收口（用户体感"自己断了"）。
        assertEquals(40_000, AgentLevels.stagePromptTokenLimit(0))
        assertEquals(40_000, AgentLevels.stagePromptTokenLimit(50_000))
        // 128k 窗口：80% = 102,400 > 40k；自动压缩线 70%=89,600 会先兜住，不会误收口。
        assertEquals(104_857, AgentLevels.stagePromptTokenLimit(128 * 1024))
        // 1M 窗口：80% = 838,860；压缩线 70%≈734k 先兜住。
        assertEquals(838_860, AgentLevels.stagePromptTokenLimit(1_048_576))
    }

    @Test
    fun `complex tool step budget allows real long tasks`() {
        assertEquals(24, AgentLevels.COMPLEX_TASK_MAX_TOOL_STEPS)
        assertTrue("必须明显大于 4（真机 4 步一断的根因）", AgentLevels.COMPLEX_TASK_MAX_TOOL_STEPS >= 16)
    }

    @Test
    fun `stage step budget auto-extends instead of stopping the task`() {
        // 用户 2026-11-08 明确要求：任务没做完就不要停；24 步到线后自动续期。
        assertEquals(24, AgentLevels.stageStepLimit(0))
        assertEquals(48, AgentLevels.stageStepLimit(1))
        assertEquals(24 * (AgentLevels.STAGE_AUTO_EXTENSIONS + 1), AgentLevels.stageStepLimit(AgentLevels.STAGE_AUTO_EXTENSIONS))
        assertTrue("自动续期必须足够多（≥6 次）", AgentLevels.STAGE_AUTO_EXTENSIONS >= 6)
    }
}
