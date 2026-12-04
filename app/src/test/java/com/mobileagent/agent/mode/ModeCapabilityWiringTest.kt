package com.mobileagent.agent.mode

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 接线守卫（2026-11-07 第二轮）：能力包/拒绝重试/自动升档必须真的接进生产链路。
 * 本仓库有"单测全绿但生产没接线"的先例（见 DEVLOG 第三十六轮）。
 */
class ModeCapabilityWiringTest {

    private fun source(relative: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/" + relative),
            File("app/src/main/java/com/mobileagent/" + relative),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到 $relative（工作目录=${File(".").absolutePath}）", found != null)
        return found!!.readText()
    }

    @Test
    fun `system prompt injects mode capability pack`() {
        val src = source("agent/SystemPrompt.kt")
        assertTrue("系统提示词必须注入模式能力包", src.contains("ModeCapabilityPacks.promptFor(level)"))
        assertTrue("能力包必须是独立段落（RUN）", src.contains("MODE_PACK"))
    }

    @Test
    fun `skill router has mode aware routing`() {
        val src = source("agent/SkillRouter.kt")
        assertTrue(src.contains("fun routeForMode("))
        assertTrue("领域技能兜底必须存在", src.contains("领域能力包兜底"))
    }

    @Test
    fun `agent loop wires refusal guard and auto upgrade`() {
        val src = source("agent/AgentLoop.kt")
        assertTrue("拒绝检测必须接线", src.contains("RefusalGuard.detect(assistantText)"))
        assertTrue("拒绝重试次数必须受上限保护", src.contains("RefusalGuard.MAX_REWRITE_NUDGES"))
        // 2026-11-15 全档位三层消化器：表述重写 → 渠道切换 → 兜底提示，必须有接线证据。
        assertTrue("渠道切换决策必须接线", src.contains("AfterNoToolCalls.ContinueLoopOnNewChannel"))
        assertTrue("主循环必须真的执行渠道切换", src.contains("failover?.switchToAllowed(routes.indices.toSet())"))
        assertTrue("渠道用尽时必须有兜底提示", src.contains("RefusalGuard.exhaustedNotice()"))
        assertTrue("上游内容过滤也要触发消化器", src.contains("content_filter"))
        assertTrue("自动档中途领域升级必须接线", src.contains("AutoDomainEscalation.next("))
        assertTrue(src.contains("maybeUpgradeAutoDomain(step, result.toolCalls, result.fullText)"))
        assertTrue("升级后要刷新工具层档位", src.contains("AgentRunLevelHolder.set(conversationId, next)"))
    }

    @Test
    fun `runtime label marks mid-run escalation`() {
        val src = source("agent/AgentLevel.kt")
        assertTrue("升档后 UI 标签必须带标记", src.contains("（升档）"))
    }
}
