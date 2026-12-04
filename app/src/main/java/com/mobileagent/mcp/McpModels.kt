package com.mobileagent.mcp

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** MCP 工具定义（tools/list 返回的单条）。 */
@Serializable
data class McpToolDef(
    val name: String,
    val description: String = "",
    val inputSchema: JsonObject = JsonObject(emptyMap()),
)

/** initialize + tools/list 的结果。 */
data class McpConnectResult(
    val serverName: String?,
    val protocolVersion: String?,
    val tools: List<McpToolDef>,
)

/** tools/call 的结果。 */
data class McpCallResult(
    val isError: Boolean,
    val text: String,
)
