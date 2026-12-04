package com.mobileagent.ui.mcp

import com.mobileagent.data.db.McpServerEntity
import com.mobileagent.mcp.McpPresets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** MCP 页搜索 + 筛选。 */
class McpFilteringTest {

    private fun server(name: String, url: String, enabled: Boolean = true, id: Long = 0) = McpServerEntity(
        id = id,
        name = name,
        url = url,
        enabled = enabled,
        createdAt = 0,
    )

    private val servers = listOf(
        server("agg", "http://127.0.0.1:8788/mcp", enabled = true, id = 1),
        server("exa", "https://mcp.exa.ai/mcp", enabled = false, id = 2),
    )

    @Test
    fun serverSearchMatchesNameAndUrl() {
        assertEquals(listOf("agg"), McpFiltering.applyServers(servers, "AGG", McpFilter.ALL).map { it.name })
        assertEquals(listOf("exa"), McpFiltering.applyServers(servers, "exa.ai", McpFilter.ALL).map { it.name })
        assertEquals(2, McpFiltering.applyServers(servers, "", McpFilter.ALL).size)
    }

    @Test
    fun serverFilterByEnabledState() {
        assertEquals(listOf("agg"), McpFiltering.applyServers(servers, "", McpFilter.ENABLED).map { it.name })
        assertEquals(listOf("exa"), McpFiltering.applyServers(servers, "", McpFilter.DISABLED).map { it.name })
    }

    /** 预设改成云端下发后，这里用样例数据（结构同服务器条目）。 */
    private val presets = listOf(
        McpPresets.Preset("cloudflare-docs", "https://docs.mcp.cloudflare.com/mcp", "搜索 Cloudflare 官方文档"),
        McpPresets.Preset("exa", "https://mcp.exa.ai/mcp", "联网搜索与网页抓取"),
    )

    @Test
    fun presetsAreSearchableByNoteAndUrl() {
        val hit = McpFiltering.filterPresets(presets, "cloudflare", emptySet())
        assertTrue(hit.any { it.name == "cloudflare-docs" })

        val byNote = McpFiltering.filterPresets(presets, "官方文档", emptySet())
        assertTrue("说明里带「官方文档」的都要命中", byNote.size >= 1)

        assertEquals(presets.size, McpFiltering.filterPresets(presets, "", emptySet()).size)
    }

    @Test
    fun canHideAlreadyAddedPresets() {
        val added = setOf(presets.first().url)
        val shown = McpFiltering.filterPresets(presets, "", added, hideAdded = true)
        assertEquals(presets.size - 1, shown.size)
        assertTrue(shown.none { it.url in added })
    }
}
