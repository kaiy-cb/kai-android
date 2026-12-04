package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** P1 失败换路：错误文本 → 类型 → 针对性建议；每类每轮只提示一次（接线守卫）。 */
class ToolFailureAdvisorTest {

    @Test
    fun `permission failures are classified`() {
        assertEquals(
            ToolFailureAdvisor.Kind.PERMISSION,
            ToolFailureAdvisor.classify("run_shell", "cat: /data/x: Permission denied"),
        )
    }

    @Test
    fun `timeouts not-found bad-args network are classified`() {
        assertEquals(ToolFailureAdvisor.Kind.TIMEOUT, ToolFailureAdvisor.classify("run_shell", "工具执行超时"))
        assertEquals(ToolFailureAdvisor.Kind.NOT_FOUND, ToolFailureAdvisor.classify("read_file", "No such file or directory"))
        assertEquals(ToolFailureAdvisor.Kind.BAD_ARGS, ToolFailureAdvisor.classify("edit_file", "invalid json: unexpected token"))
        assertEquals(ToolFailureAdvisor.Kind.NETWORK, ToolFailureAdvisor.classify("web_fetch", "SSL handshake failed, connection refused"))
        assertEquals(ToolFailureAdvisor.Kind.UNKNOWN, ToolFailureAdvisor.classify("plan", "ok"))
    }

    @Test
    fun `advice exists for known kinds and is actionable`() {
        listOf(
            ToolFailureAdvisor.Kind.PERMISSION,
            ToolFailureAdvisor.Kind.TIMEOUT,
            ToolFailureAdvisor.Kind.NOT_FOUND,
            ToolFailureAdvisor.Kind.BAD_ARGS,
            ToolFailureAdvisor.Kind.NETWORK,
        ).forEach { kind ->
            val advice = ToolFailureAdvisor.advice(kind, "run_shell")
            assertNotNull("$kind 应有建议", advice)
            assertTrue("$kind 建议应说明换路", advice!!.contains("不要") || advice.contains("换") || advice.contains("先"))
        }
        assertNull(ToolFailureAdvisor.advice(ToolFailureAdvisor.Kind.UNKNOWN, "run_shell"))
    }

    @Test
    fun `agent loop wires advice once per kind`() {
        val src = listOf(
            File("src/main/java/com/mobileagent/agent/AgentLoop.kt"),
            File("app/src/main/java/com/mobileagent/agent/AgentLoop.kt"),
        ).firstOrNull { it.isFile }?.readText() ?: error("找不到 AgentLoop.kt")
        assertTrue(src.contains("val failureAdviceKeys = mutableSetOf<String>()"))
        assertTrue(src.contains("ToolFailureAdvisor.classify(call.name, output)"))
        assertTrue(src.contains("gates.failureAdviceKeys.add(kind.name)"))
    }
}
