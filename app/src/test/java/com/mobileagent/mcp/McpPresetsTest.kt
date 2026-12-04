package com.mobileagent.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 预设内容改成云端下发后（防拆包），APK 里剩的规矩是「收到云端条目先过闸」：
 * 只留远程 HTTPS（本机/局域网/明文一律不要——手机上连不通或不该连）、名字非空、按地址去重。
 * 「内置」标记改为按传入列表比对（地址被改过就不算）。
 */
class McpPresetsTest {

    @Test
    fun sanitizeKeepsOnlyRemoteHttpsWithName() {
        val raw = listOf(
            McpPresets.Preset("ok", "https://example.com/mcp", "正常条目"),
            McpPresets.Preset("plain", "http://example.com/mcp", "明文不要"),
            McpPresets.Preset("", "https://example.com/x", "缺名字不要"),
            McpPresets.Preset("  ", "https://example.com/y", "空名字不要"),
        )
        val clean = McpPresets.sanitize(raw)
        assertEquals(1, clean.size)
        assertEquals("ok", clean.first().name)
    }

    @Test
    fun sanitizeTrimsAndDedupesByUrl() {
        val raw = listOf(
            McpPresets.Preset(" a ", "https://example.com/mcp/", " 说明 "),
            McpPresets.Preset("b", " https://example.com/mcp ", "dupe"),
        )
        val clean = McpPresets.sanitize(raw)
        assertEquals("末尾斜杠不算不同条目", 1, clean.size)
        assertEquals("a", clean.first().name)
        assertEquals("说明", clean.first().note)
    }

    @Test
    fun builtinMatchIgnoresTrailingSlashOnly() {
        val presets = listOf(McpPresets.Preset("demo", "https://mcp.example.com/mcp", "示例"))
        assertTrue(McpPresets.isBuiltin("https://mcp.example.com/mcp", presets))
        assertTrue("末尾斜杠也算同一个地址", McpPresets.isBuiltin("https://mcp.example.com/mcp/", presets))
        assertFalse("自建地址不算内置", McpPresets.isBuiltin("https://example.com/mcp", presets))
        assertFalse("同域名不同路径不算内置", McpPresets.isBuiltin("https://mcp.example.com/other", presets))
        assertFalse("列表为空（未同步）时谁都不算内置", McpPresets.isBuiltin("https://mcp.example.com/mcp", emptyList()))
    }
}
