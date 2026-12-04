package com.mobileagent.agent

import com.mobileagent.tools.ui.PreviewHtml
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Agent 质量改造回归矩阵（2026-11-08）。
 *
 * 目的：把这几轮真机 A/B 中定下的"代码级脚手架"钉成一组回归断言，
 * 以后任何人改 AgentLoop/AgentLevels 都不能悄悄把它们拆掉（本仓库有过"单测绿但生产没接线"的先例）。
 * 这些断言不替代真机 A/B，只守住"行为契约"。
 */
class AgentQualityRegressionTest {

    @Test
    fun `cheap task fast paths are conservative`() {
        // 闲聊/纯文本任务：省掉工具 schema 的固定开销
        assertTrue(AgentLevels.isChitchatTask("hi"))
        assertTrue(AgentLevels.isNoToolChatTask("翻译这句话：hello world"))
        // 带任务词/工具信号的不许走 fast path
        assertFalse(AgentLevels.isChitchatTask("hi 帮我写个脚本"))
        assertFalse(AgentLevels.isNoToolChatTask("翻译这个文件里的内容"))
        assertFalse(AgentLevels.isNoToolChatTask("分析这个 APK"))
    }

    @Test
    fun `complex task scaffolds are pinned`() {
        // P1 计划强制
        assertTrue(AgentLevels.needsPlanFirst(AgentLevel.REVERSE, "逆向分析这个应用的登录校验流程"))
        assertFalse(AgentLevels.needsPlanFirst(AgentLevel.REVERSE, "写一个 Frida hook 模板（脚本）"))
        // 阶段预算（前瞻式）与复杂任务步数上限
        assertTrue(AgentLevels.LONG_TASK_MAX_PROMPT_TOKENS in 30_000..80_000)
        assertEquals(24, AgentLevels.COMPLEX_TASK_MAX_TOOL_STEPS)
        // 有界逆向硬收口
        assertEquals(8, AgentLevels.REVERSE_BOUNDED_HARD_STOP_STEPS)
    }

    @Test
    fun `tool output and scope policies are conservative`() {
        // 工具结果按类型封顶（不改变真实执行，只减少回灌噪音）
        assertEquals(ToolOutputPolicy.SHELL_CAP, ToolOutputPolicy.allowed("run_shell", 26_000))
        assertEquals(ToolOutputPolicy.DIR_CAP, ToolOutputPolicy.allowed("list_dir", 26_000))
        // 按任务隐藏重 schema
        assertTrue("screenshot" in ToolScopePolicy.hiddenFor(AgentLevel.REVERSE, "分析 APK 结构"))
        assertFalse("screenshot" in ToolScopePolicy.hiddenFor(AgentLevel.DEVELOP, "帮我在手机上截图"))
        // 按任务裁剪自动组：简单任务只保留 verify
        val simple = ToolGroupPolicy.groupsFor(
            setOf("code", "build", "browser", "verify", "misc"),
            "Read /nonexistent/kai-test.txt",
            hasWorkspace = false,
        )
        assertEquals(setOf("verify"), simple)
    }

    @Test
    fun `failure classification and preview fallback are wired`() {
        assertEquals(
            ToolFailureAdvisor.Kind.PERMISSION,
            ToolFailureAdvisor.classify("run_shell", "Permission denied"),
        )
        assertEquals(
            ToolFailureAdvisor.Kind.NOT_FOUND,
            ToolFailureAdvisor.classify("read_file", "No such file"),
        )
        assertNull(ToolFailureAdvisor.advice(ToolFailureAdvisor.Kind.UNKNOWN, "run_shell"))
        // 网页渲染失败必须有静态检查兜底（不是假装成功）
        val check = PreviewHtml.staticCheck("<html><body>hi</body></html>")
        assertTrue(check.ok)
    }
}
