package com.mobileagent.tools

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 接线守卫（F2-3，2026-11-04）：计划模式的只读白名单必须真的接在**唯一执行收口**上，
 * 不能只是 [com.mobileagent.agent.ModePolicy] 里一份漂亮的集合。
 *
 * 仓库里已有同类先例（SpawnAgentsTimeoutWiringTest / EvidenceGateWiringTest /
 * BackgroundVerifyExposureWiringTest）：纯逻辑单测只能证明函数本身，证明不了生产接线；
 * 本仓库出过"单测全绿但生产没接线"的事故，所以这里读源码钉死。
 */
class PlanModeGateWiringTest {

    @Test
    fun toolRegistryExecuteGatesPlanModeThroughAdmission() {
        // 2026-11-07 工具流水线 P1.1：计划模式门禁从"ToolRegistry 内联 if"收进统一执行准入
        // （ToolAdmission.resolveDispatch），保证暴露口径与执行口径同源。
        // 这里仍然钉死三件事，任何一环被拆掉都会红：
        // ① ToolRegistry.execute 必须走准入；② 准入里必须真的调 ModePolicy；③ 被拒必须直接 return。
        val registry = source("tools/ToolRegistry.kt")
        assertTrue(
            "ToolRegistry.execute 必须走统一执行准入 ToolAdmission.resolveDispatch（否则计划模式门禁形同虚设）",
            registry.contains("ToolAdmission.resolveDispatch(name, staticCtx)") &&
                registry.contains("ToolAdmission.resolveDispatch(name, dispatchCtx)"),
        )
        val admission = source("tools/pipeline/ToolAdmission.kt")
        assertTrue(
            "计划模式门禁必须由 ToolAdmission 调用 ModePolicy.planModeBlockedTool",
            admission.contains("ModePolicy.planModeBlockedTool(name, ctx.argumentsJson)"),
        )
        assertTrue(
            "门禁必须只在「PLAN 模式且本轮未确认计划」时生效",
            admission.contains("if (ctx.modePlan && !ctx.planConfirmed)"),
        )
        assertTrue(
            "被拒时必须直接返回 error，不执行工具",
            registry.contains("is com.mobileagent.tools.pipeline.ToolDispatchDecision.Denied") &&
                registry.contains("return ToolResult.error(decision.message)"),
        )
    }

    @Test
    fun modePolicyUsesAllowlistNotBlocklist() {
        val src = source("agent/ModePolicy.kt")
        assertTrue("计划模式必须用只读白名单", src.contains("PLAN_READ_ONLY_TOOLS"))
        assertTrue("计划模式必须 fail-closed（不在白名单即拒绝）", src.contains("if (name in PLAN_READ_ONLY_TOOLS) null"))
        assertTrue(
            "副作用清单必须存在（行为文档 + 覆盖测试用）",
            src.contains("SIDE_EFFECT_TOOLS"),
        )
    }

    private fun source(rel: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/$rel"),
            File("app/src/main/java/com/mobileagent/$rel"),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到 $rel（工作目录=${File(".").absolutePath}）", found != null)
        return found!!.readText()
    }
}
