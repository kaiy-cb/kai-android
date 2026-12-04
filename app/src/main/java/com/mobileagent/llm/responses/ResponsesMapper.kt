package com.mobileagent.llm.responses

import com.mobileagent.llm.LlmMessage
import com.mobileagent.llm.LlmToolCall
import com.mobileagent.llm.LlmToolDef
import com.mobileagent.llm.Role
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * 内部消息模型 → OpenAI Responses API（/v1/responses，Codex CLI 同款协议）的请求/响应映射。
 *
 * input 是一个"条目数组"：文本消息用 role 条目，工具调用/结果用 function_call /
 * function_call_output 条目（与 Chat Completions 把它们塞进 messages 数组不同）。
 */
object ResponsesMapper {

    // ------------------------------------------------------------ 请求体

    fun buildRequestBody(
        model: String,
        messages: List<LlmMessage>,
        tools: List<LlmToolDef>,
        stream: Boolean,
        reasoningEffort: String? = null,
        /**
         * 是否要求服务端返回 reasoning 的加密载体（`reasoning.encrypted_content`）。
         *
         * store=false 时推理模型的多轮工具回环默认会丢推理链（审计 P1-9）；带上
         * encrypted_content 后把 reasoning item 原样回放，才能保持连续性。
         * 辅助请求（压缩/标题）不需要，传 false 省 token。
         */
        includeReasoning: Boolean = true,
        /** 输出 token 上限（2026-10 审计 P1-3）；null = 不发送 */
        maxOutputTokens: Int? = null,
    ): String = buildJsonObject {
        put("model", model)
        put("stream", stream)
        put("store", false) // 无状态对话：不要求服务端保存 response 供后续引用
        if (includeReasoning) {
            putJsonArray("include") { add(JsonPrimitive("reasoning.encrypted_content")) }
        }
        // 不带输出上限时完全依赖供应商默认值：长工具参数会被截断（真机 2026-10 实测）
        maxOutputTokens?.let { put("max_output_tokens", it) }
        reasoningEffort?.takeIf { it.isNotBlank() }?.let {
            putJsonObject("reasoning") { put("effort", it) }
        }
        putJsonArray("input") {
            messages.forEach { m -> mapMessageList(m).forEach { add(it) } }
        }
        if (tools.isNotEmpty()) {
            putJsonArray("tools") {
                tools.forEach { t ->
                    add(
                        buildJsonObject {
                            put("type", "function")
                            put("name", t.name)
                            put("description", t.description)
                            put("parameters", t.parametersJson)
                        },
                    )
                }
            }
            put("tool_choice", "auto")
        }
    }.toString()

    fun mapMessage(m: LlmMessage): JsonObject = when {
        m.role == Role.TOOL ->
            buildJsonObject {
                put("type", "function_call_output")
                put("call_id", m.toolCallId ?: "")
                put("output", m.content ?: "")
            }

        m.role == Role.SYSTEM ->
            buildJsonObject {
                put("role", "system")
                putJsonArray("content") {
                    add(textPart("input_text", m.content ?: ""))
                }
            }

        m.role == Role.ASSISTANT ->
            buildJsonObject {
                put("role", "assistant")
                putJsonArray("content") {
                    add(textPart("output_text", m.content ?: ""))
                }
            }

        else -> // USER
            buildJsonObject {
                put("role", "user")
                putJsonArray("content") {
                    if (!m.content.isNullOrBlank() || m.imagesBase64.isEmpty()) {
                        add(textPart("input_text", m.content ?: ""))
                    }
                    m.imagesBase64.forEach { b64 ->
                        add(
                            buildJsonObject {
                                put("type", "input_image")
                                put("image_url", "data:image/jpeg;base64,$b64")
                            },
                        )
                    }
                }
            }
    }

    /**
     * assistant 带 tool_calls 的消息会展开为多个条目（文本条目 + 每个调用一个 function_call 条目）。
     */
    fun mapMessageList(m: LlmMessage): List<JsonObject> {
        // store=false + 推理模型：把上一轮的 reasoning item（含 encrypted_content）原样放回
        // input 最前面，否则多轮工具调用会丢失推理连续性（审计 P1-9）。
        val replay = if (m.role == Role.ASSISTANT) reasoningItemsForReplay(m.providerState) else emptyList()
        if (m.toolCalls.isEmpty()) return replay + listOf(mapMessage(m))
        val out = ArrayList<JsonObject>(replay.size + m.toolCalls.size + 1)
        out.addAll(replay)
        if (!m.content.isNullOrBlank()) {
            out.add(
                buildJsonObject {
                    put("role", "assistant")
                    putJsonArray("content") { add(textPart("output_text", m.content.orEmpty())) }
                },
            )
        }
        m.toolCalls.forEach { tc ->
            out.add(
                buildJsonObject {
                    put("type", "function_call")
                    put("call_id", tc.id)
                    put("name", tc.name)
                    put("arguments", tc.arguments)
                },
            )
        }
        return out
    }

    /** 解析并清洗上一轮保存的 reasoning 条目（只保留回放必需字段）。 */
    internal fun reasoningItemsForReplay(raw: String?): List<JsonObject> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            (Json.parseToJsonElement(raw) as? JsonArray)?.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                if ((obj["type"] as? JsonPrimitive)?.content != "reasoning") return@mapNotNull null
                val encrypted = (obj["encrypted_content"] as? JsonPrimitive)?.content
                if (encrypted.isNullOrBlank()) return@mapNotNull null
                buildJsonObject {
                    put("type", "reasoning")
                    put("encrypted_content", encrypted)
                    (obj["summary"] as? JsonArray)?.let { put("summary", it) }
                }
            }.orEmpty()
        } catch (t: Throwable) {
            emptyList()
        }
    }

    private fun textPart(type: String, text: String): JsonObject = buildJsonObject {
        put("type", type)
        put("text", text)
    }

    // ------------------------------------------------------------ 响应解析

    /** 从非流式 / response.completed 的 response 对象里提取文本与工具调用。 */
    fun extractResponse(json: Json, responseObj: JsonObject): Extracted {
        val output = responseObj["output"] as? JsonArray ?: JsonArray(emptyList())
        val text = StringBuilder()
        val thinking = StringBuilder()
        val calls = ArrayList<LlmToolCall>()
        val reasoningItems = ArrayList<JsonObject>()
        for (item in output) {
            val obj = item as? JsonObject ?: continue
            when ((obj["type"] as? JsonPrimitive)?.content) {
                "message" -> {
                    val content = obj["content"] as? JsonArray ?: continue
                    for (part in content) {
                        val p = part as? JsonObject ?: continue
                        if ((p["type"] as? JsonPrimitive)?.content == "output_text") {
                            text.append((p["text"] as? JsonPrimitive)?.content ?: "")
                        }
                    }
                }

                // 思考条目：summary 里的 reasoning 摘要文本 + 原始 reasoning item（含加密载体）
                "reasoning" -> {
                    // 回放用：只有带 encrypted_content 的条目才需要在下一轮原样送回
                    if (!(obj["encrypted_content"] as? JsonPrimitive)?.content.isNullOrBlank()) {
                        reasoningItems.add(obj)
                    }
                    val summary = obj["summary"] as? JsonArray ?: continue
                    for (part in summary) {
                        val p = part as? JsonObject ?: continue
                        if ((p["type"] as? JsonPrimitive)?.content == "summary_text") {
                            thinking.append((p["text"] as? JsonPrimitive)?.content ?: "")
                        }
                    }
                }

                "function_call" -> {
                    val id = (obj["call_id"] as? JsonPrimitive)?.content
                        ?: (obj["id"] as? JsonPrimitive)?.content
                        ?: "call_${calls.size}"
                    val name = (obj["name"] as? JsonPrimitive)?.content ?: continue
                    calls.add(
                        LlmToolCall(
                            id = id,
                            name = name,
                            arguments = (obj["arguments"] as? JsonPrimitive)?.content ?: "{}",
                        ),
                    )
                }
            }
        }
        val usage = responseObj["usage"] as? JsonObject
        return Extracted(
            fullText = text.toString(),
            toolCalls = calls,
            promptTokens = (usage?.get("input_tokens") as? JsonPrimitive)?.content?.toIntOrNull(),
            completionTokens = (usage?.get("output_tokens") as? JsonPrimitive)?.content?.toIntOrNull(),
            cachedTokens = ((usage?.get("input_tokens_details") as? JsonObject)
                ?.get("cached_tokens") as? JsonPrimitive)?.content?.toIntOrNull(),
            fullThinking = thinking.toString().takeIf { it.isNotEmpty() },
            providerState = reasoningItems.takeIf { it.isNotEmpty() }
                ?.let { list -> JsonArray(list).toString() },
        )
    }

    /** 从 SSE 事件 data 里取出事件类型；[DONE] 返回 null。 */
    fun eventType(dataPayload: String): String? = try {
        val root = Json.parseToJsonElement(dataPayload) as? JsonObject ?: return null
        (root["type"] as? JsonPrimitive)?.content
    } catch (t: Throwable) {
        null
    }

    /** response.completed 事件里的 response 对象。 */
    fun completedResponse(json: Json, dataPayload: String): JsonObject? = try {
        val root = json.parseToJsonElement(dataPayload) as? JsonObject ?: return null
        root["response"] as? JsonObject
    } catch (t: Throwable) {
        null
    }

    data class Extracted(
        val fullText: String,
        val toolCalls: List<LlmToolCall>,
        val promptTokens: Int? = null,
        val completionTokens: Int? = null,
        val cachedTokens: Int? = null,
        /** output 里 type=reasoning 条目的摘要文本 */
        val fullThinking: String? = null,
        /** 原始 reasoning item（含 encrypted_content）JSON 数组，下一轮回放用。 */
        val providerState: String? = null,
    )

    /** 从错误响应体里提取可读信息（复用 Chat Completions 的 error.message 结构）。 */
    fun extractErrorMessage(body: String): String {
        if (body.isBlank()) return "（无响应体）"
        return try {
            val root = Json.parseToJsonElement(body) as? JsonObject
            val err = root?.get("error")
            val msg = when (err) {
                is JsonObject -> (err["message"] as? JsonPrimitive)?.content
                is JsonPrimitive -> err.content
                else -> null
            }
            msg?.take(600) ?: body.take(500)
        } catch (t: Throwable) {
            body.take(500)
        }
    }
}
