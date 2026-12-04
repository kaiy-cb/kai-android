package com.mobileagent.mcp

/**
 * MCP 工具在模型侧的暴露名：`mcp__<serverSlug>__<toolSlug>`。
 *
 * 审批/规则表需要按"服务器"归组（第三方服务器默认要用户确认一次），
 * 所以这里提供从暴露名反解 server 的纯函数（可单测）。
 */
object McpNames {

    private const val PREFIX = "mcp__"

    /** 从暴露名取服务器 slug；不是 MCP 工具或格式异常时返回 null。 */
    fun serverSlugOfExposedName(exposedName: String): String? {
        if (!exposedName.startsWith(PREFIX)) return null
        val rest = exposedName.removePrefix(PREFIX)
        val slug = rest.substringBefore("__").trim()
        return slug.ifBlank { null }
    }
}
