package com.mobileagent.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 运行状态行里的工具标签（纯逻辑，可单测）。
 *
 * 为什么需要：状态行原来只写「正在执行 run_shell…」——一个跑了 223 秒的命令，
 * 用户盯着屏幕完全不知道它在干什么（真实反馈：一直在搞来搞去，不知道在搞啥）。
 * 现在把工具的关键参数带上一小段（命令 / 网址 / 路径 / 搜索词），一眼能看懂。
 *
 * 约束：**短**（≤ [MAX_EXCERPT] 字符）且已压平空白——它是状态行，不是日志。
 */
object ToolStatusLabel {

    const val MAX_EXCERPT = 42

    private val json = Json { ignoreUnknownKeys = true }

    /** 每种工具"最能让用户看懂"的那个参数字段。 */
    private fun excerptField(name: String): String? = when (name) {
        "run_shell" -> "command"
        "download_file", "web_fetch", "open_deep_link" -> "url"
        "read_file", "write_file", "edit_file", "list_dir", "search_files", "repo_map" -> "path"
        "web_search", "search_code" -> "query"
        "input_text" -> "text"
        "tap" -> "element_id"
        "open_app" -> "key"
        "mcp_call" -> "tool"
        "spawn_agent" -> "task"
        else -> null
    }

    /**
     * 例：`run_shell：curl -L https://example.com/a.zip` / `web_search：Frida 最新版本`
     * 参数取不到时退化为工具名本身（与旧行为一致）。
     */
    fun label(name: String, argsJson: String): String {
        if (name == "spawn_agents") {
            val title = firstTaskTitle(argsJson) ?: return "spawn_agents：并行子代理"
            return "spawn_agents：" + title.take(MAX_EXCERPT)
        }
        val field = excerptField(name) ?: return name
        val value = argString(argsJson, field) ?: return name
        val flat = value.replace(Regex("\\s+"), " ").trim()
        if (flat.isEmpty()) return name
        return "$name：" + flat.take(MAX_EXCERPT) + if (flat.length > MAX_EXCERPT) "…" else ""
    }

    /** spawn_agents 的第一个子任务标题（状态行用），解析失败返回 null。 */
    private fun firstTaskTitle(argsJson: String): String? = runCatching {
        val root = json.parseToJsonElement(argsJson.ifBlank { "{}" }) as? JsonObject
            ?: return@runCatching null
        val tasks = root["tasks"] as? kotlinx.serialization.json.JsonArray
            ?: return@runCatching null
        val first = tasks.firstOrNull() as? JsonObject ?: return@runCatching null
        (first["title"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
            ?: (first["task"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun argString(argsJson: String, key: String): String? = runCatching {
        val root = json.parseToJsonElement(argsJson.ifBlank { "{}" }) as? JsonObject
            ?: return@runCatching null
        (root[key] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
    }.getOrNull()
}
