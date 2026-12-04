package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 有界逆向接线守卫（2026-11-10 完成判定加固后重写）。
 *
 * 历史：2026-11-08 曾用"隐藏 web_search + 到 8 步清空工具"硬收口；真机证明这会把还能
 * 一次交付的任务逼成半成品，用户明确要求移除。现在只保留**预算提示**，工具始终可用。
 */
class BoundedReverseWiringTest {

    private fun agentLoopSource(): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/agent/AgentLoop.kt"),
            File("app/src/main/java/com/mobileagent/agent/AgentLoop.kt"),
        )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("找不到 AgentLoop.kt（工作目录=${File(".").absolutePath}）")
    }

    @Test
    fun `bounded reverse budget constant is pinned`() {
        assertEquals(8, AgentLevels.REVERSE_BOUNDED_HARD_STOP_STEPS)
        assertTrue(AgentLevels.isBoundedScriptTask("写一个 Frida hook 模板"))
        assertTrue(AgentLevels.isBoundedScriptTask("给我一个 smali 示例"))
        assertTrue(!AgentLevels.isBoundedScriptTask("逆向分析这个 APK 的签名算法"))
    }

    @Test
    fun `bounded reverse no longer hides web search`() {
        val src = agentLoopSource()
        assertTrue("必须识别有界逆向任务", src.contains("val boundedReverse ="))
        assertTrue("必须把 boundedReverse 传进 prepareStepTools", src.contains("boundedReverse = boundedReverse,"))
        assertFalse(
            "有界逆向不再隐藏 web_search",
            src.contains("boundedReverse && def.name == \"web_search\""),
        )
        assertFalse("searchAllowed 过滤已移除", src.contains("val searchAllowed ="))
    }

    @Test
    fun `bounded reverse budget shows a notice instead of clearing tools`() {
        val src = agentLoopSource()
        assertTrue(
            "到预算步数只提示预算，不再清空工具",
            src.contains("boundedReverse && step >= AgentLevels.REVERSE_BOUNDED_HARD_STOP_STEPS"),
        )
        assertTrue("必须有预算提示文案", src.contains("【客户端·预算提示】有界逆向任务本轮已执行"))
        assertTrue("per-run 只提示一次", src.contains("gates.boundedReverseBudgetWarned"))
        // 旧的"不再提供工具 / 用已有证据收口"话术必须消失。
        assertFalse(src.contains("有界逆向任务已到 "))
        assertFalse(src.contains("不再提供工具。请直接用已有内容交付"))
    }
}
