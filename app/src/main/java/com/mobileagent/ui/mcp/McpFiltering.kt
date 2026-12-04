package com.mobileagent.ui.mcp

import com.mobileagent.data.db.McpServerEntity
import com.mobileagent.mcp.McpPresets

/** MCP 列表的筛选维度（作用于「已配置」那一栏）。 */
enum class McpFilter(val label: String) {
    ALL("全部"),
    ENABLED("已启用"),
    DISABLED("已关闭"),
}

/** MCP 页的搜索 + 筛选（纯逻辑，便于单测）。 */
object McpFiltering {

    fun applyServers(servers: List<McpServerEntity>, query: String, filter: McpFilter): List<McpServerEntity> =
        servers.filter { matchesServer(it, query, filter) }

    fun matchesServer(server: McpServerEntity, query: String, filter: McpFilter): Boolean {
        val okFilter = when (filter) {
            McpFilter.ALL -> true
            McpFilter.ENABLED -> server.enabled
            McpFilter.DISABLED -> !server.enabled
        }
        if (!okFilter) return false
        val q = query.trim().lowercase()
        if (q.isEmpty()) return true
        return server.name.lowercase().contains(q) || server.url.lowercase().contains(q)
    }

    /** 内置预设按「名字 / 说明 / 地址」搜；搜的时候顺手把已添加的也算命中。 */
    fun filterPresets(
        presets: List<McpPresets.Preset>,
        query: String,
        addedUrls: Set<String>,
        hideAdded: Boolean = false,
    ): List<McpPresets.Preset> {
        val q = query.trim().lowercase()
        return presets.filter { preset ->
            if (hideAdded && preset.url in addedUrls) return@filter false
            if (q.isEmpty()) return@filter true
            preset.name.lowercase().contains(q) ||
                preset.note.lowercase().contains(q) ||
                preset.url.lowercase().contains(q)
        }
    }
}
