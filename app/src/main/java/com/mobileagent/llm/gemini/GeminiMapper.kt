package com.mobileagent.llm.gemini

import com.mobileagent.llm.LlmMessage
import com.mobileagent.llm.LlmToolDef
import com.mobileagent.llm.Role
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * 内部消息模型 → Gemini generateContent 请求体。
 *
 * 关键差异：
 * - 角色是 user / model（没有 assistant/tool）；
 * - 工具调用是 model 消息 parts 里的 functionCall；
 * - 工具结果是 user 消息 parts 里的 functionResponse（需要工具名 + response 对象）；
 * - 图片是 inlineData parts；
 * - system 用 systemInstruction。
 */
object GeminiMapper {

    fun buildRequestBody(
        messages: List<LlmMessage>,
        tools: List<LlmToolDef>,
        /** 思考预算（token）；Gemini 2.5 系使用 */
        thinkingBudget: Int? = null,
        /** 思考档位枚举；Gemini 3.x+ 使用（旧参数在该版本会报错） */
        thinkingLevel: String? = null,
        /** 输出 token 上限（2026-10 审计 P1-3）；null = 不发送 */
        maxOutputTokens: Int? = null,
    ): String = buildJsonObject {
        val systems = messages.filter { it.role == Role.SYSTEM }
            .mapNotNull { it.content?.takeIf { c -> c.isNotBlank() } }
        if (systems.isNotEmpty()) {
            putJsonObject("systemInstruction") {
                putJsonArray("parts") {
                    add(buildJsonObject { put("text", systems.joinToString("\n\n")) })
                }
            }
        }

        putJsonArray("contents") {
            val visible = messages.filter { it.role != Role.SYSTEM }
            var i = 0
            while (i < visible.size) {
                val m = visible[i]
                if (m.role == Role.TOOL) {
                    // Gemini 要求 functionResponse 数量与上一轮 functionCall 数对齐；
                    // 连续多个工具结果必须合并成**同一条** user 消息（否则部分版本 400）。
                    add(
                        buildJsonObject {
                            put("role", "user")
                            putJsonArray("parts") {
                                while (i < visible.size && visible[i].role == Role.TOOL) {
                                    val t = visible[i]
                                    add(
                                        buildJsonObject {
                                            putJsonObject("functionResponse") {
                                                // Gemini 需要工具名而非调用 id；这里用 toolName 或回退 id
                                                put("name", t.toolName ?: t.toolCallId ?: "tool")
                                                putJsonObject("response") {
                                                    put("result", t.content ?: "")
                                                }
                                            }
                                        },
                                    )
                                    i++
                                }
                            }
                        },
                    )
                    continue
                }
                when (m.role) {
                    Role.ASSISTANT -> {
                        add(
                            buildJsonObject {
                                put("role", "model")
                                putJsonArray("parts") {
                                    m.content?.takeIf { it.isNotBlank() }?.let {
                                        add(buildJsonObject { put("text", it) })
                                    }
                                    m.toolCalls.forEach { tc ->
                                        add(
                                            buildJsonObject {
                                                putJsonObject("functionCall") {
                                                    put("name", tc.name)
                                                    put("args", parseArgs(tc.arguments))
                                                }
                                                // Gemini 3 官方要求：工具回环必须把上一轮返回的
                                                // thoughtSignature 原样带回 functionCall part，
                                                // 否则第二次调用会 400 / 推理链断裂（协议审计 P0-2）。
                                                tc.thoughtSignature?.takeIf { it.isNotBlank() }?.let {
                                                    put("thoughtSignature", it)
                                                }
                                            },
                                        )
                                    }
                                    if (m.content.isNullOrBlank() && m.toolCalls.isEmpty()) {
                                        add(buildJsonObject { put("text", "") })
                                    }
                                }
                            },
                        )
                    }

                    else -> {
                        add(
                            buildJsonObject {
                                put("role", "user")
                                putJsonArray("parts") {
                                    m.imagesBase64.forEach { b64 ->
                                        add(
                                            buildJsonObject {
                                                putJsonObject("inlineData") {
                                                    put("mimeType", "image/jpeg")
                                                    put("data", b64)
                                                }
                                            },
                                        )
                                    }
                                    m.content?.takeIf { it.isNotBlank() }?.let {
                                        add(buildJsonObject { put("text", it) })
                                    }
                                    if (m.content.isNullOrBlank() && m.imagesBase64.isEmpty()) {
                                        add(buildJsonObject { put("text", "") })
                                    }
                                }
                            },
                        )
                    }
                }
                i++
            }
        }

        if (tools.isNotEmpty()) {
            putJsonArray("tools") {
                add(
                    buildJsonObject {
                        putJsonArray("functionDeclarations") {
                            tools.forEach { t ->
                                add(
                                    buildJsonObject {
                                        put("name", t.name)
                                        put("description", t.description)
                                        put("parameters", sanitizeSchema(t.parametersJson))
                                    },
                                )
                            }
                        }
                    },
                )
            }
        }

        if (thinkingBudget != null || thinkingLevel != null || maxOutputTokens != null) {
            putJsonObject("generationConfig") {
                // 输出上限：不带时完全依赖默认值，长工具参数会被截断（真机 2026-10 实测过）
                maxOutputTokens?.let { put("maxOutputTokens", it) }
                if (thinkingBudget != null || thinkingLevel != null) {
                    putJsonObject("thinkingConfig") {
                        thinkingBudget?.let { put("thinkingBudget", it) }
                        thinkingLevel?.let { put("thinkingLevel", it) }
                    }
                }
            }
        }
    }.toString()

    /** Gemini 的 parameters 是 OpenAPI 子集，去掉它不接受的字段（如 additionalProperties/$schema）。 */
    private fun sanitizeSchema(schema: JsonObject): JsonObject {
        val allowed = setOf(
            "type", "description", "properties", "required", "items", "enum", "format", "nullable",
        )
        return JsonObject(
            schema.entries.filter { (key, _) -> key in allowed }.associate { (key, value) ->
                val cleaned = when (key) {
                    "properties" -> (value as? JsonObject)?.let { props ->
                        JsonObject(props.mapValues { (_, v) -> sanitizeSchema((v as? JsonObject) ?: JsonObject(emptyMap())) })
                    } ?: JsonObject(emptyMap())

                    "items" -> (value as? JsonObject)?.let { sanitizeSchema(it) } ?: value
                    else -> value
                }
                key to cleaned
            },
        )
    }

    private fun parseArgs(raw: String): JsonObject = try {
        (jsonParser.parseToJsonElement(raw.ifBlank { "{}" }) as? JsonObject) ?: JsonObject(emptyMap())
    } catch (t: Throwable) {
        JsonObject(emptyMap())
    }

    private val jsonParser = Json { ignoreUnknownKeys = true }

    /** 从 Gemini 错误响应体提取可读信息。 */
    fun extractError(body: String): String {
        if (body.isBlank()) return "（无响应体）"
        return try {
            val root = jsonParser.parseToJsonElement(body) as? JsonObject
            val err = root?.get("error") as? JsonObject
            val msg = (err?.get("message") as? JsonPrimitive)?.content
            msg?.take(600) ?: body.take(500)
        } catch (t: Throwable) {
            body.take(500)
        }
    }

    /** 非流式响应取文本。 */
    fun extractNonStreamText(body: String): String = try {
        val root = jsonParser.parseToJsonElement(body) as? JsonObject
        partsText(root)
    } catch (t: Throwable) {
        ""
    }

    private fun partsText(root: JsonObject?): String {
        val candidates = root?.get("candidates") as? JsonArray ?: return ""
        val parts = ((candidates.firstOrNull() as? JsonObject)
            ?.get("content") as? JsonObject)
            ?.get("parts") as? JsonArray ?: return ""
        return parts.mapNotNull { el ->
            ((el as? JsonObject)?.get("text") as? JsonPrimitive)?.content
        }.joinToString("")
    }
}
