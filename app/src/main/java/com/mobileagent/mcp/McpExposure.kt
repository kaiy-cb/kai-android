package com.mobileagent.mcp

/**
 * MCP 工具的**暴露策略**（纯逻辑，可单测）：
 *
 * 背景（真机实测）：用户装了 9 台 MCP 服务器，其中 agg 有 184 个工具、mt 有 49 个，
 * 全部内联时每轮请求要带 **274 个工具定义 ≈ 229KB ≈ 6~7 万 token**。
 * 前缀缓存能兜住大部分，但缓存一失效就要重新 prefill 23 万字符，高峰期就会明显慢，
 * 而且部分供应商对请求体大小有硬限制。
 *
 * 策略（服务器仍然一直开着，只是 schema 不再全部内联）：
 * - 工具少的服务器 → schema 直接给模型（调用最直接、最可靠）；
 * - 工具多的服务器 → 收进「网关」：模型用 mcp_list_tools 看清单/参数结构，
 *   用 mcp_call 调用。调用次数不变，payload 大幅下降。
 */
object McpExposure {

    /** 单服务器工具数超过它就收进网关（旧策略）。 */
    const val PER_SERVER_INLINE_LIMIT = 16

    /** 内联 schema 的总字符预算（旧策略；超预算的服务器按工具数从小到大依次挪进网关）。 */
    const val INLINE_BUDGET_CHARS = 60_000

    /**
     * 性能 P0-3（2026-10-19 报告）：默认瘦身策略——只让工具很少的服务器内联，
     * 其余全部走 mcp_list_tools / mcp_call 网关。真机 A/B 可用 debug op 切回旧策略。
     */
    const val SLIM_PER_SERVER_INLINE_LIMIT = 4
    const val SLIM_INLINE_BUDGET_CHARS = 12_000

    @Volatile
    var slimEnabled: Boolean = true

    fun effectiveInlineLimit(): Int =
        if (slimEnabled) SLIM_PER_SERVER_INLINE_LIMIT else PER_SERVER_INLINE_LIMIT

    fun effectiveInlineBudget(): Int =
        if (slimEnabled) SLIM_INLINE_BUDGET_CHARS else INLINE_BUDGET_CHARS

    data class ServerSize(val name: String, val toolCount: Int, val schemaChars: Int)

    data class Plan(val inline: List<String>, val gateway: List<String>)

    /**
     * 分流：按工具数从小到大尝试内联，放得下就内联，放不下（或单台就超过上限）就进网关。
     * 这样「小服务器直接用、大服务器按需取」是自然结果，而不是拍脑袋定的名单。
     */
    fun plan(servers: List<ServerSize>): Plan {
        val inline = ArrayList<String>()
        val gateway = ArrayList<String>()
        var used = 0
        val limit = effectiveInlineLimit()
        val budget = effectiveInlineBudget()
        servers.sortedBy { it.toolCount }.forEach { server ->
            val fits = server.toolCount <= limit &&
                used + server.schemaChars <= budget
            if (fits) {
                inline.add(server.name)
                used += server.schemaChars
            } else {
                gateway.add(server.name)
            }
        }
        return Plan(inline, gateway)
    }
}
