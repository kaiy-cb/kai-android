package com.mobileagent.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** P0 单步固定开销：没提界面/网页的逆向/开发任务不发 UI/浏览器重的工具 schema。 */
class ToolScopePolicyTest {

    @Test
    fun `reverse and develop tasks hide heavy ui and web tools by default`() {
        val hidden = ToolScopePolicy.hiddenFor(AgentLevel.REVERSE, "分析 com.android.settings APK 结构")
        assertTrue("应隐藏 UI 工具", "screenshot" in hidden && "tap" in hidden)
        assertTrue("应隐藏浏览器工具", "browser_open" in hidden && "preview_html" in hidden)
    }

    @Test
    fun `ui tasks keep ui tools`() {
        val hidden = ToolScopePolicy.hiddenFor(AgentLevel.DEVELOP, "帮我在手机上点击按钮，截个图看看界面")
        assertFalse("screenshot" in hidden)
        assertFalse("tap" in hidden)
        assertTrue("没提网页仍可隐藏浏览器工具", "browser_open" in hidden)
    }

    @Test
    fun `web tasks keep browser tools`() {
        val hidden = ToolScopePolicy.hiddenFor(AgentLevel.DEVELOP, "做一个 HTML 网页并用浏览器预览")
        assertFalse("browser_open" in hidden)
        assertFalse("preview_html" in hidden)
        assertTrue("没提界面仍可隐藏 UI 工具", "screenshot" in hidden)
    }

    @Test
    fun `daily mode is not scoped here`() {
        assertTrue(ToolScopePolicy.hiddenFor(AgentLevel.DAILY, "分析 APK").isEmpty())
    }

    @Test
    fun `agent loop wires the scope filter`() {
        val src = listOf(
            File("src/main/java/com/mobileagent/agent/AgentLoop.kt"),
            File("app/src/main/java/com/mobileagent/agent/AgentLoop.kt"),
        ).firstOrNull { it.isFile }?.readText() ?: error("找不到 AgentLoop.kt")
        assertTrue(src.contains("ToolScopePolicy.hiddenFor(agentSpec.effective, userText)"))
        assertTrue(src.contains("taskHiddenTools: Set<String> = emptySet()"))
        assertTrue(src.contains("def.name !in taskHiddenTools"))
        // 2026-11-10：有界逆向不再单独隐藏 web_search；过滤只剩三闸门。
        assertTrue(src.contains("subagentAllowed && domainAllowed && scopeAllowed"))
    }
}
