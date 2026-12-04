package com.mobileagent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具分类图标（2026-11-09 用户要求：终端/文件/技能/云端等调用都有统一图标）。
 *
 * 分类是纯逻辑；图标映射错了用户会"看图标猜错能力"，所以按主航道工具锁死。
 */
class ToolVisualsTest {

    @Test
    fun `terminal and file tools are distinct`() {
        assertEquals(ToolCategory.TERMINAL, toolCategoryOf("run_shell"))
        assertEquals(ToolCategory.TERMINAL, toolCategoryOf("terminal_run"))
        assertEquals(ToolCategory.FILE, toolCategoryOf("read_file"))
        assertEquals(ToolCategory.FILE, toolCategoryOf("apply_patch"))
        assertEquals(ToolCategory.FILE, toolCategoryOf("search_code"))
    }

    @Test
    fun `skill mcp cloud build and reverse have their own icons`() {
        assertEquals(ToolCategory.SKILL, toolCategoryOf("use_skill"))
        assertEquals(ToolCategory.MCP, toolCategoryOf("mcp_call"))
        assertEquals(ToolCategory.MCP, toolCategoryOf("mcp__github__search"))
        assertEquals(ToolCategory.CLOUD, toolCategoryOf("cloud_run"))
        assertEquals(ToolCategory.CLOUD, toolCategoryOf("cloud_env"))
        assertEquals(ToolCategory.CLOUD, toolCategoryOf("cloud_env"))
        assertEquals(ToolCategory.BUILD, toolCategoryOf("android_build"))
        assertEquals(ToolCategory.REVERSE, toolCategoryOf("frida_run"))
        assertEquals(ToolCategory.REVERSE, toolCategoryOf("apk_analyze"))
    }

    @Test
    fun `web ui team memory plan media are classified`() {
        assertEquals(ToolCategory.WEB, toolCategoryOf("web_search"))
        assertEquals(ToolCategory.BROWSER, toolCategoryOf("browser_open"))
        assertEquals(ToolCategory.UI, toolCategoryOf("tap"))
        assertEquals(ToolCategory.SCREEN, toolCategoryOf("screenshot"))
        assertEquals(ToolCategory.TEAM, toolCategoryOf("spawn_agents"))
        assertEquals(ToolCategory.TEAM, toolCategoryOf("team_task"))
        assertEquals(ToolCategory.MEMORY, toolCategoryOf("memory_write"))
        assertEquals(ToolCategory.PLAN, toolCategoryOf("plan"))
        assertEquals(ToolCategory.MEDIA, toolCategoryOf("preview_html"))
        assertEquals(ToolCategory.IMAGE, toolCategoryOf("ui_diff"))
    }

    @Test
    fun `unknown tool falls back to generic category`() {
        assertEquals(ToolCategory.TOOL, toolCategoryOf("brand_new_tool_2027"))
        assertFalse(toolCategoryOf("mcp_call") == ToolCategory.TOOL)
    }

    @Test
    fun `every category has a non-empty label`() {
        ToolCategory.entries.forEach { category ->
            assertTrue("分类 ${category.name} 缺少中文名", category.label.isNotBlank())
        }
    }
}
