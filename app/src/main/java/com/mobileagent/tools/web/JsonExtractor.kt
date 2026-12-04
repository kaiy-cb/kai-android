package com.mobileagent.tools.web

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * JSON 接口的"字段提取"（2026-11-04 用户要求：不要把整段原始 JSON 塞给模型）。
 *
 * 用法（web_fetch 的 json_fields 参数，逗号分隔）：
 * - 简单字段：`tag_name,name,published_at`
 * - 数组字段：`assets[].name,assets[].browser_download_url`
 * - 整个标量数组：`labels[]`
 *
 * 根是数组时（如 GitHub releases 列表）按"每条记录的字段"输出；
 * 根是对象时按"字段: 值"输出。纯函数，可单测。
 */
object JsonExtractor {

    private val prettyJson = Json { prettyPrint = true }

    data class Projection(
        val text: String,
        /** 根数组时的总条数；对象或标量时为 1。 */
        val totalItems: Int,
        val shownItems: Int,
    )

    private data class Path(
        val raw: String,
        val base: List<String>,
        val inner: List<String>,
        val hasArray: Boolean,
    )

    /** 是否是合法 JSON（只看结构，不依赖 Content-Type）。 */
    fun isJson(body: String): Boolean {
        val t = body.trim()
        if (!(t.startsWith("{") || t.startsWith("[") || t.startsWith("\""))) return false
        return runCatching { Json.parseToJsonElement(t) }.isSuccess
    }

    /** 格式化整段 JSON（长内容截断并提示改用 json_fields）。 */
    fun pretty(body: String, maxChars: Int = 12000): String? {
        val el = runCatching { Json.parseToJsonElement(body.trim()) }.getOrNull() ?: return null
        val out = runCatching { prettyJson.encodeToString(JsonElement.serializer(), el) }.getOrNull() ?: return null
        return if (out.length <= maxChars) {
            out
        } else {
            out.take(maxChars) + "\n…（JSON 较长已截断；建议用 json_fields 只取需要的字段，如 tag_name,assets[].name）"
        }
    }

    /** 按字段提取；格式不合法/字段为空返回 null。 */
    fun project(body: String, fieldsCsv: String, maxItems: Int = 20): Projection? {
        val root = runCatching { Json.parseToJsonElement(body.trim()) }.getOrNull() ?: return null
        val paths = fieldsCsv.split(',', '，', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map(::parsePath)
        if (paths.isEmpty()) return null
        return when (root) {
            is JsonArray -> {
                val limit = maxItems.coerceIn(1, 100)
                val shown = root.take(limit)
                val text = buildString {
                    append("共 ").append(root.size).append(" 项，展示前 ").append(shown.size).append(" 项：\n")
                    shown.forEachIndexed { index, item ->
                        append("#").append(index + 1).append("\n")
                        paths.forEach { path ->
                            append("  ").append(path.raw).append(": ")
                                .append(renderPath(item, path)).append("\n")
                        }
                    }
                    if (root.size > shown.size) {
                        append("…还有 ").append(root.size - shown.size).append(" 项（可调大 max_items）")
                    }
                }
                Projection(text.trimEnd(), root.size, shown.size)
            }

            is JsonObject -> {
                val text = buildString {
                    paths.forEach { path ->
                        if (path.hasArray) {
                            append(path.raw).append(": ").append(renderPath(root, path)).append("\n")
                        } else {
                            val value = resolve(root, path.base)
                            append(path.raw).append(": ")
                                .append(if (value == null) "（缺失）" else render(value)).append("\n")
                        }
                    }
                }
                Projection(text.trimEnd(), 1, 1)
            }

            else -> null
        }
    }

    private fun parsePath(raw: String): Path {
        val idx = raw.indexOf("[]")
        if (idx < 0) {
            return Path(raw, base = raw.split('.').filter { it.isNotBlank() }, inner = emptyList(), hasArray = false)
        }
        val baseRaw = raw.substring(0, idx).trimEnd('.')
        val innerRaw = raw.substring(idx + 2).trimStart('.')
        return Path(
            raw = raw,
            base = baseRaw.split('.').filter { it.isNotBlank() },
            inner = innerRaw.split('.').filter { it.isNotBlank() },
            hasArray = true,
        )
    }

    private fun renderPath(element: JsonElement, path: Path): String {
        val baseEl = if (path.base.isEmpty()) element else resolve(element, path.base) ?: return "（缺失）"
        if (!path.hasArray) return render(baseEl)
        val array = baseEl as? JsonArray ?: return "（不是数组）"
        if (path.inner.isEmpty()) return array.joinToString("; ") { render(it) }
        return array.joinToString("; ") { item ->
            val value = resolve(item, path.inner)
            if (value == null) "（缺失）" else render(value)
        }
    }

    private fun resolve(element: JsonElement, segments: List<String>): JsonElement? {
        var current: JsonElement = element
        for (segment in segments) {
            val obj = current as? JsonObject ?: return null
            current = obj[segment] ?: return null
        }
        return current
    }

    private fun render(element: JsonElement): String = when (element) {
        is JsonPrimitive -> element.content
        is JsonArray -> element.joinToString(", ") { render(it) }
        is JsonObject -> element.toString()
    }
}
