package com.mobileagent.tools.pipeline

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 接线守卫（P1.1 工具流水线，2026-11-07；R5/`docs/TESTING-RULES.md`）：**删除接线必须变红**。
 *
 * 本仓库有过"单测全绿但生产没接线"的先例（EvidenceGate、TokenMeter）。工具流水线的
 * 三层（条件准入 / 参数预检 / 批次执行器）都是纯逻辑模块，单测只能证明模块对；
 * 这里用源码守卫钉死"它们真的接在生产路径上"：
 *
 * - `ToolRegistry.defs` → `ToolAdmission.resolveExposure`（暴露口径）
 * - `ToolRegistry.execute` → `ToolAdmission.resolveDispatch`（执行口径）
 * - `ToolRegistry.execute` → `ToolArgsValidator.validate`（参数预检）
 * - `AgentLoop.executeToolBatch` 并行分支 → `ToolExecutor.runBatch`（并发上限/超时/结算）
 */
class ToolPipelineWiringTest {

    private fun source(relative: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/$relative"),
            File("app/src/main/java/com/mobileagent/$relative"),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到 $relative（工作目录=${File(".").absolutePath}）", found != null)
        return found!!.readText()
    }

    @Test
    fun registryExposureGoesThroughAdmission() {
        val src = source("tools/ToolRegistry.kt")
        assertTrue(
            "defs() 的暴露过滤必须走 ToolAdmission.resolveExposure（否则准入又回到内联判断）",
            Regex("ToolAdmission\\s*\\n?\\.resolveExposure\\(").containsMatchIn(src) ||
                Regex("ToolAdmission.resolveExposure\\(").containsMatchIn(src),
        )
        assertTrue(
            "ToolRuntimeContext 必须由运行时开关组装（记忆/后台虚拟屏/UI 通道/分组）",
            Regex("ToolRuntimeContext\\(").containsMatchIn(src),
        )
    }

    @Test
    fun registryDispatchGoesThroughAdmissionAndArgsValidator() {
        val src = source("tools/ToolRegistry.kt")
        assertTrue(
            "execute() 的执行准入必须走 ToolAdmission.resolveDispatch",
            Regex("ToolAdmission.resolveDispatch\\(").containsMatchIn(src),
        )
        assertTrue(
            "参数预检必须真的调用 ToolArgsValidator.validate（删掉接线测试变红）",
            Regex("ToolArgsValidator.validate\\(tool, argumentsJson\\)").containsMatchIn(src),
        )
        // 旧的内联门禁不能再各自 return（否则"两个口径"会漂移）。计划模式的唯一判定入口
        // 现在在 ToolAdmission 里，ToolRegistry 里不应再直接调 ModePolicy.planModeBlockedTool。
        assertFalse(
            "ToolRegistry 不应再内联计划模式门禁（已收进 ToolAdmission）",
            Regex("ModePolicy.planModeBlockedTool\\(").containsMatchIn(src),
        )
    }

    @Test
    fun agentLoopParallelBatchUsesToolExecutor() {
        val src = source("agent/AgentLoop.kt")
        assertTrue(
            "并行工具批必须跑 ToolExecutor.runBatch（并发上限/超时/恰好一次结算）",
            Regex("ToolExecutor.runBatch\\(").containsMatchIn(src),
        )
        assertTrue(
            "并行批必须用执行器的并发上限常量，而不是无上限 async",
            Regex(
                "concurrency\\s*=\\s*(?:com\\.mobileagent\\.tools\\.pipeline\\.)?ToolExecutor\\.DEFAULT_CONCURRENCY",
            ).containsMatchIn(src),
        )
        assertTrue(
            "工具声明的独占标志必须参与并行判定（concurrencySafe=false 不得进并行批）",
            Regex("toolRegistry.concurrencySafeFor\\(").containsMatchIn(src),
        )
        assertTrue(
            "执行器必须读取工具声明的超时预算（timeoutOf）",
            Regex("timeoutOf\\s*=\\s*\\{").containsMatchIn(src),
        )
    }

    @Test
    fun agentToolExposesHostMetadata() {
        val src = source("tools/Tool.kt")
        assertTrue(
            "AgentTool 必须带宿主专用元数据 timeoutMs（不发给模型）",
            Regex("val timeoutMs: Long\\?").containsMatchIn(src),
        )
        assertTrue(
            "AgentTool 必须带宿主专用元数据 concurrencySafe（不发给模型）",
            Regex("val concurrencySafe: Boolean\\?").containsMatchIn(src),
        )
    }
}
