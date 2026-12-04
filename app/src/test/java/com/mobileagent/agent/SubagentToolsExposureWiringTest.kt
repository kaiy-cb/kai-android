package com.mobileagent.agent

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 接线守卫（2026-11-01 审计 P1）：子代理"提示词 / 工具 schema"必须**同一口径**。
 *
 * 真实缺陷：[AgentLevels.subagentToolsExposed] 的效果是"自动档中途升专家不开放子代理"，
 * 但修复前只有工具 schema 过滤用它，系统提示词仍按 `effective == EXPERT` 输出
 * "能力目录含 subagent / 逆向档可派"，升档通知还无条件写"可派子代理"——模型被告知
 * 有能力却调不到（多花步骤、口头声称）。本仓库出过"单测全绿但生产没接线"的事故，
 * 故用源码守卫钉死：两处都只允许调 `AgentLevels.subagentToolsExposed`，不允许再手写表达式。
 */
class SubagentToolsExposureWiringTest {

    private fun source(relative: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/agent/$relative"),
            File("app/src/main/java/com/mobileagent/agent/$relative"),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到 $relative（工作目录=${File(".").absolutePath}）", found != null)
        return found!!.readText()
    }

    @Test
    fun toolSchemaFilterUsesSingleSourceOfTruth() {
        val src = source("AgentLoop.kt")
        assertTrue(
            "工具 schema 过滤必须调 AgentLevels.subagentToolsExposed（否则与提示词口径会再次漂移）",
            src.contains("val subagentVisible = AgentLevels.subagentToolsExposed(agentSpec.effective)"),
        )
        // 旧的手写表达式必须消失（只允许存在于 AgentLevels.subagentToolsExposed 内部）
        assertFalse(
            "AgentLoop 不应再手写子代理暴露表达式 (requestedLevel != AgentLevel.AUTO || autoStartExpert)",
            src.contains("(requestedLevel != AgentLevel.AUTO || autoStartExpert)"),
        )
    }

    @Test
    fun systemPromptGetsTheSameSubagentFlag() {
        val src = source("AgentLoop.kt")
        assertTrue(
            "SystemPrompt.build 必须收到与 tools 同一口径的 subagentUsable",
            src.contains("subagentUsable = AgentLevels.subagentToolsExposed(agentSpec.effective)"),
        )
        // 自动档升档通知文案要按可见性分叉（不允许时不能写"可派子代理"）
        assertTrue(
            "子代理可用性必须由档位单一口径决定",
            src.contains("AgentLevels.subagentToolsExposed("),
        )
        // 专家 verifier 闸门 / 并行提醒也不能再要求调不存在的子代理
        assertTrue(
            "verifier 闸门应受 subagentUsable 约束",
            src.contains("subagentUsable &&"),
        )
        assertTrue(
            "「该派并行子代理了」提醒应受 subagentToolsExposed 约束",
            src.contains("AgentLevels.subagentToolsExposed(agentSpec.effective) &&"),
        )
    }

    @Test
    fun systemPromptRendersFromTheFlagNotFromLevelAlone() {
        val src = source("SystemPrompt.kt")
        assertTrue("能力目录必须按 subagentUsable 输出（2026-11-07 全免费后不再乘会员态）", src.contains("includeSubagent = subagentUsable,"))
        assertTrue("能力边界必须有「未开放子代理」分支", src.contains("system.agent_level.expert_no_subagent"))
        assertFalse(
            "能力目录不能只按档位判断（旧 bug 源头）",
            src.contains("includeSubagent = agentLevel == AgentLevel.REVERSE"),
        )
    }

    @Test
    fun segmentedExpertFactLineForbidsSubagentPromises() {
        val src = source("AgentLevel.kt")
        assertTrue(
            "spec 必须接受 subagentExposed 参数（factLine 依赖它）",
            src.contains("subagentExposed: Boolean = subagentToolsExposed(effective)"),
        )
        assertTrue(
            "无子代理的事实行必须明确「本轮不派子代理」",
            src.contains("本轮不派子代理") || src.contains("本轮未开放子代理"),
        )
    }
}
