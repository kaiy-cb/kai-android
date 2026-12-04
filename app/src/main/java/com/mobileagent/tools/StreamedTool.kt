package com.mobileagent.tools

import kotlinx.serialization.json.JsonObject

/**
 * 支持流式输出的工具：执行过程中把增量输出（如 run_shell 的 stdout）
 * 推给 [onOutput]，供工具卡实时展示。
 * 不实现此接口的工具走单次返回。
 */
interface StreamedAgentTool : AgentTool {
    suspend fun executeWithStream(args: JsonObject, onOutput: suspend (String) -> Unit): ToolResult
}
