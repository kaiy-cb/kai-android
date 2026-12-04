package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 状态行的工具标签：带上一小段关键参数（命令/网址/路径），让用户知道"在跑什么"。
 * 排障需求换来的（真实反馈：跑了 223 秒的命令，界面只写「正在执行 run_shell…」）。
 */
class ToolStatusLabelTest {

    @Test
    fun runShellShowsCommandExcerpt() {
        val label = ToolStatusLabel.label("run_shell", "{\"command\":\"ls -la /sdcard/Download\"}")
        assertEquals("run_shell：ls -la /sdcard/Download", label)
    }

    @Test
    fun longCommandIsTruncatedWithEllipsis() {
        val long = "curl -L https://example.com/" + "a".repeat(200)
        val label = ToolStatusLabel.label("run_shell", "{\"command\":\"$long\"}")
        assertTrue("要截断", label.contains("…"))
        assertTrue("总长受控", label.length <= "run_shell：".length + ToolStatusLabel.MAX_EXCERPT + 1)
    }

    @Test
    fun whitespaceIsCollapsed() {
        val label = ToolStatusLabel.label("run_shell", "{\"command\":\"echo  a\\n\\n  b\"}")
        assertEquals("run_shell：echo a b", label)
    }

    @Test
    fun urlAndPathFieldsPerTool() {
        assertTrue(
            ToolStatusLabel.label("web_fetch", "{\"url\":\"https://x.dev/a\"}")
                .startsWith("web_fetch：https://x.dev/a"),
        )
        assertTrue(
            ToolStatusLabel.label("read_file", "{\"path\":\"/sdcard/a.txt\"}")
                .startsWith("read_file：/sdcard/a.txt"),
        )
        assertTrue(
            ToolStatusLabel.label("web_search", "{\"query\":\"Frida 最新版本\"}")
                .startsWith("web_search：Frida 最新版本"),
        )
    }

    @Test
    fun missingOrBrokenArgsFallBackToToolName() {
        assertEquals("run_shell", ToolStatusLabel.label("run_shell", "{}"))
        assertEquals("run_shell", ToolStatusLabel.label("run_shell", "not-json"))
        assertEquals("dump_screen", ToolStatusLabel.label("dump_screen", "{}"))
        assertEquals("mcp_call", ToolStatusLabel.label("mcp_call", "{\"tool\":\"   \"}"))
    }
}
