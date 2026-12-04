package com.mobileagent.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 接线守卫（2026-11-01 审计 P1）：子代理超时不能再把整轮任务打成失败。
 *
 * 真实缺陷：`withTimeout` 抛的 TimeoutCancellationException 是 CancellationException 子类，
 * 被 `catch (ce) { throw ce }` 继续上抛 → 逃出工具层 → AgentLoop 里 `checkNotNull(toolResult)`
 * 抛 `IllegalStateException("Required value was null.")`，用户看到英文异常、整轮作废。
 * 纯逻辑单测证明不了这条执行路径，故读源码钉死：
 * ① 工具层用 withTimeoutOrNull 并构造可读 TaskOutcome；② 主循环不再 checkNotNull。
 */
class SpawnAgentsTimeoutWiringTest {

    private fun source(rel: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/$rel"),
            File("app/src/main/java/com/mobileagent/$rel"),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到 $rel（工作目录=${File(".").absolutePath}）", found != null)
        return found!!.readText()
    }

    @Test
    fun subagentTimeoutReturnsOutcomeInsteadOfThrowing() {
        val src = source("tools/SpawnAgentsTool.kt")
        // 2026-11-19：超时改为可配置（timeoutSec 参数化），锚点从常量改成变量形式；
        // 契约不变——超时必须 withTimeoutOrNull 转结果，绝不让 TimeoutCancellationException 逃出。
        assertTrue(
            "子任务超时必须用 withTimeoutOrNull 转成结果",
            src.contains("withTimeoutOrNull(timeoutSec * 1000L)"),
        )
        assertFalse(
            "不能再让 TimeoutCancellationException 逃出工具层：withTimeout(TASK_TIMEOUT_MS)",
            src.contains("withTimeout(TASK_TIMEOUT_MS)"),
        )
        assertTrue(
            "超时必须回收部分进展（Progress 传入 run）",
            src.contains("toolDefs,") && src.contains("progress,"),
        )
        assertTrue(
            "超时要构造可读任务结果（含已产生的过程）",
            src.contains("SpawnAgentsSpec.timeoutOutcome(spec"),
        )
    }

    @Test
    fun agentLoopDoesNotCrashOnMissingToolResult() {
        val loop = source("agent/AgentLoop.kt")
        assertFalse(
            "checkNotNull(toolResult) 会把整轮任务打成失败，必须移除",
            loop.contains("checkNotNull(toolResult)"),
        )
        assertTrue(
            "工具被中断时要落一条失败结果并继续本步",
            loop.contains("工具执行被中断，没有返回结果"),
        )
    }
}
