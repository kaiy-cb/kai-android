package com.mobileagent.llm.openai

import com.mobileagent.llm.LlmMessage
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

/** 内部消息模型 → OpenAI Chat Completions 请求体。 */
object OpenAiMapper {

    fun buildRequestBody(
        model: String,
        messages: List<LlmMessage>,
        tools: List<LlmToolDef>,
        stream: Boolean,
        reasoningEffort: String? = null,
        /**
         * 流式请求是否要求服务端在最后一个 chunk 返回 usage。
         * OpenAI 官方默认**不返回**，必须显式 stream_options.include_usage（协议审计 P1-1）。
         * 个别严格的中转会不认这个字段，OpenAiClient 会做一次"去掉该字段重试"的降级。
         */
        includeUsage: Boolean = true,
        /**
         * 输出 token 上限（2026-10 审计 P1-3）。null = 不发送。
         * 字段名按模型族选择（推理模型 max_completion_tokens / 官方老 GPT max_tokens /
         * 第三方兼容端点不发），避免被不认识的字段拒绝。
         */
        maxTokens: Int? = null,
    ): String = buildJsonObject {
        put("model", model)
        put("stream", stream)
        if (stream && includeUsage) {
            putJsonObject("stream_options") { put("include_usage", true) }
        }
        // 仅在用户显式选择时发送；部分兼容端点不认这个字段而报错，因此默认不发送
        reasoningEffort?.takeIf { it.isNotBlank() }?.let { put("reasoning_effort", it) }
        // 输出被供应商默认值截断时，工具参数会变成半截 JSON（真机 2026-10 两次实测）：
        // 能确定字段名的模型族显式带上上限，被截断时 AgentLoop 会走"从断点继续"。
        maxTokens?.let { limit ->
            com.mobileagent.llm.ModelCapabilities.openAiMaxTokensField(model)?.let { field ->
                put(field, limit)
            }
        }
        putJsonArray("messages") { messages.forEach { add(mapMessage(it)) } }
        if (tools.isNotEmpty()) {
            putJsonArray("tools") {
                tools.forEach { t ->
                    add(
                        buildJsonObject {
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", t.name)
                                put("description", t.description)
                                put("parameters", t.parametersJson)
                            }
                        },
                    )
                }
            }
            put("tool_choice", "auto")
        }
    }.toString()

    fun mapMessage(m: LlmMessage): JsonObject = buildJsonObject {
        put("role", m.role.wire)
        when {
            m.role == Role.TOOL -> {
                put("tool_call_id", m.toolCallId ?: "")
                put("content", m.content ?: "")
            }

            m.toolCalls.isNotEmpty() -> {
                put("content", m.content ?: "")
                putJsonArray("tool_calls") {
                    m.toolCalls.forEach { tc ->
                        add(
                            buildJsonObject {
                                put("id", tc.id)
                                put("type", "function")
                                putJsonObject("function") {
                                    put("name", tc.name)
                                    put("arguments", tc.arguments)
                                }
                            },
                        )
                    }
                }
            }

            m.imagesBase64.isNotEmpty() -> {
                putJsonArray("content") {
                    add(
                        buildJsonObject {
                            put("type", "text")
                            put("text", m.content ?: "")
                        },
                    )
                    m.imagesBase64.forEach { b64 ->
                        add(
                            buildJsonObject {
                                put("type", "image_url")
                                putJsonObject("image_url") { put("url", "data:image/jpeg;base64,$b64") }
                            },
                        )
                    }
                }
            }

            else -> put("content", m.content ?: "")
        }
    }

    /** 从非流式响应里取 choices[0].message.content。 */
    fun extractNonStreamContent(json: Json, body: String): String {
        return try {
            val root = json.parseToJsonElement(body) as? JsonObject
            val choices = root?.get("choices") as? JsonArray
            val message = (choices?.firstOrNull() as? JsonObject)?.get("message") as? JsonObject
            val content = message?.get("content")
            if (content is JsonPrimitive && content.isString) content.content else ""
        } catch (t: Throwable) {
            ""
        }
    }

    /** 从错误响应体里尽量提取可读的错误信息。 */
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
