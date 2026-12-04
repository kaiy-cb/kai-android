package com.mobileagent.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * MCP 配置导入的纯解析逻辑（可单测）。
 *
 * 支持格式：
 * - `{"mcpServers": {"名称": {"url": "...", "headers": {...}}}}`（Claude Desktop / 通用）
 * - `[{"name": "...", "url": "..."}]`（数组）
 * - `{"name": "...", "url": "..."}`（单个）
 */
object McpImportParser {

    data class Entry(val name: String, val url: String, val headersJson: String?)

    data class ParseResult(
        val entries: List<Entry> = emptyList(),
        val skipped: List<String> = emptyList(),
        val error: String? = null,
    )

    fun parse(json: Json, raw: String): ParseResult {
        val root = try {
            json.parseToJsonElement(raw.trim())
        } catch (t: Throwable) {
            return ParseResult(error = "JSON 解析失败：${t.message}")
        }

        val pairs = ArrayList<Pair<String, JsonObject>>()
        when (root) {
            is JsonObject -> {
                val servers = root["mcpServers"] as? JsonObject
                if (servers != null) {
                    servers.entries.forEach { (key, value) ->
                        (value as? JsonObject)?.let { pairs.add(key to it) }
                    }
                    if (pairs.isEmpty()) return ParseResult(error = "mcpServers 里没有可识别的服务器配置")
                } else if (root["url"] != null || root["command"] != null) {
                    val name = (root["name"] as? JsonPrimitive)?.content ?: "导入的服务器"
                    pairs.add(name to root)
                } else {
                    return ParseResult(
                        error = "未找到 mcpServers 字段。请粘贴形如 {\"mcpServers\": {\"名称\": {\"url\": \"...\"}}} 的配置",
                    )
                }
            }

            is JsonArray -> root.forEach { element ->
                val obj = element as? JsonObject ?: return@forEach
                val name = (obj["name"] as? JsonPrimitive)?.content ?: "导入的服务器"
                pairs.add(name to obj)
            }

            else -> return ParseResult(error = "配置格式无法识别（既不是对象也不是数组）")
        }

        val entries = ArrayList<Entry>()
        val skipped = ArrayList<String>()
        pairs.forEach { (name, obj) ->
            val url = (obj["url"] as? JsonPrimitive)?.content
                ?: (obj["serverUrl"] as? JsonPrimitive)?.content
            when {
                !url.isNullOrBlank() -> {
                    val headersJson = (obj["headers"] as? JsonObject)?.let { headers ->
                        JsonObject(
                            headers.mapValues { (_, value) ->
                                JsonPrimitive((value as? JsonPrimitive)?.content ?: "")
                            },
                        ).toString()
                    }
                    entries.add(Entry(name, url, headersJson))
                }

                obj["command"] != null ->
                    skipped.add("$name：本地进程型（command/stdio）服务器，本 App 仅支持远程 HTTP 服务器")

                else -> skipped.add("$name：缺少 url 字段")
            }
        }
        if (entries.isEmpty() && skipped.isEmpty()) {
            return ParseResult(error = "没有可导入的服务器")
        }
        return ParseResult(entries = entries, skipped = skipped)
    }
}
