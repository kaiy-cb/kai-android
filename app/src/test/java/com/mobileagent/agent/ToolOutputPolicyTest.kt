package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** P0 质量改造：工具结果按类型封顶（去噪）+ 逆向模式只注入 1 个技能（上下文瘦身）。 */
class ToolOutputPolicyTest {

    @Test
    fun `shell and file outputs are capped below the step budget`() {
        assertEquals(ToolOutputPolicy.SHELL_CAP, ToolOutputPolicy.allowed("run_shell", 26_000))
        assertEquals(ToolOutputPolicy.FILE_CAP, ToolOutputPolicy.allowed("read_file", 26_000))
    }

    @Test
    fun `directory listings are capped smaller`() {
        assertEquals(ToolOutputPolicy.DIR_CAP, ToolOutputPolicy.allowed("list_dir", 26_000))
        assertEquals(ToolOutputPolicy.DIR_CAP, ToolOutputPolicy.allowed("search_files", 26_000))
    }

    @Test
    fun `web and screen outputs are capped`() {
        assertEquals(ToolOutputPolicy.WEB_CAP, ToolOutputPolicy.allowed("web_search", 26_000))
        assertEquals(ToolOutputPolicy.WEB_CAP, ToolOutputPolicy.allowed("web_fetch", 26_000))
        assertEquals(ToolOutputPolicy.SCREEN_CAP, ToolOutputPolicy.allowed("screenshot", 26_000))
        assertEquals(ToolOutputPolicy.SCREEN_CAP, ToolOutputPolicy.allowed("ui_tree", 26_000))
    }

    @Test
    fun `unknown tools keep the base allowance`() {
        assertEquals(2_500, ToolOutputPolicy.allowed("write_file", 2_500))
        assertEquals(2_500, ToolOutputPolicy.allowed("plan", 2_500))
    }

    @Test
    fun `base allowance below cap wins`() {
        assertEquals(1_200, ToolOutputPolicy.allowed("run_shell", 1_200))
        assertEquals(1, ToolOutputPolicy.allowed("run_shell", 0))
    }

    @Test
    fun `agent loop wires the policy and narrows reverse skills`() {
        val src = listOf(
            File("src/main/java/com/mobileagent/agent/AgentLoop.kt"),
            File("app/src/main/java/com/mobileagent/agent/AgentLoop.kt"),
        ).firstOrNull { it.isFile }?.readText() ?: error("找不到 AgentLoop.kt")
        org.junit.Assert.assertTrue("必须使用工具结果策略", src.contains("ToolOutputPolicy.allowed("))
        org.junit.Assert.assertTrue(
            "逆向模式只注入 1 个技能",
            src.contains("limit = if (agentSpec.effective == AgentLevel.REVERSE) 1 else 3"),
        )
    }
}
