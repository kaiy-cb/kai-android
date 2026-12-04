package com.mobileagent.llm.anthropic

import com.mobileagent.llm.LlmMessage
import com.mobileagent.llm.LlmToolDef
import com.mobileagent.llm.Role
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * 内部消息模型 → Anthropic Messages API 请求体。
 *
 * 关键差异（与 OpenAI 协议）：
 * - system 是顶层字段，不在 messages 里；
 * - assistant 的工具调用是 content 里的 tool_use 块；
 * - 工具结果是 user 消息里的 tool_result 块（连续多个会合并进同一条 user 消息）；
 * - 工具定义用 input_schema 而不是 parameters。
 */
object AnthropicMapper {

    fun buildRequestBody(
        model: String,
        messages: List<LlmMessage>,
        tools: List<LlmToolDef>,
        stream: Boolean,
        maxTokens: Int = 8192,
        /** 扩展思考预算（token）；非空时开启 thinking，且 max_tokens 必须大于预算 */
        thinkingBudget: Int? = null,
        /**
         * 订阅账号 OAuth（2026-11-04 P2）：Claude Code 订阅 token 的推理请求要求
         * system 第一块是官方身份句，否则 403。见 [com.mobileagent.data.remote.ClaudeOAuth]。
         */
        oauthIdentity: Boolean = false,
    ): String = buildJsonObject {
        put("model", model)
        /*
         * 安全护栏：如果历史里已经有"带工具调用但没存 thinking 块"的 assistant 消息
         * （老版本数据 / 云恢复 / 中途才打开思考），这一轮必须**关闭思考**，否则官方
         * 要求回传 thinking 块而我们没有 → 400。宁可不思考，也不能整轮失败。
         */
        val replayable = messages.none { it.role == Role.ASSISTANT && it.toolCalls.isNotEmpty() && it.providerState.isNullOrBlank() }
        val effectiveThinking = thinkingBudget?.takeIf { replayable }
        val effectiveMaxTokens = if (effectiveThinking != null && maxTokens <= effectiveThinking) {
            effectiveThinking + 4096
        } else {
            maxTokens
        }
        put("max_tokens", effectiveMaxTokens)
        put("stream", stream)
        if (effectiveThinking != null) {
            putJsonObject("thinking") {
                put("type", "enabled")
                put("budget_tokens", effectiveThinking)
            }
        }

        val systems = messages.filter { it.role == Role.SYSTEM }
            .mapNotNull { it.content?.takeIf { c -> c.isNotBlank() } }
        if (systems.isNotEmpty() || oauthIdentity) {
            // 显式 prompt cache 断点（审计 P1-6）：Anthropic 的缓存是"显式"的，
            // 必须自己标 cache_control；否则系统提示词每步全价（缓存读只要 0.1x）。
            // OAuth（订阅账号）时第一块必须是 Claude Code 身份句，实际系统提示词放第二块。
            putJsonArray("system") {
                if (oauthIdentity) {
                    add(
                        buildJsonObject {
                            put("type", "text")
                            put("text", com.mobileagent.data.remote.ClaudeOAuth.IDENTITY)
                        },
                    )
                }
                if (systems.isNotEmpty()) {
                    add(
                        buildJsonObject {
                            put("type", "text")
                            put("text", systems.joinToString("\n\n"))
                            putJsonObject("cache_control") { put("type", "ephemeral") }
                        },
                    )
                }
            }
        }

        putJsonArray("messages") {
            val collected = ArrayList<JsonObject>()
            messages.filter { it.role != Role.SYSTEM }.forEach { m ->
                val role = when (m.role) {
                    Role.USER -> "user"
                    Role.ASSISTANT -> "assistant"
                    Role.TOOL -> "user" // 工具结果必须放在 user 消息里
                    Role.SYSTEM -> return@forEach
                }
                val content = mapContent(m, replayThinking = effectiveThinking != null)
                val last = collected.lastOrNull()
                val lastRole = (last?.get("role") as? JsonPrimitive)?.content
                // **任意**相邻同角色消息都合并（2026-10 审计 P1-1）：
                // Anthropic 要求 user/assistant 严格交替，出现连续 user 会被
                // `invalid_request_error: roles must alternate` 拒绝。
                // 触发路径真实存在：复用确认/证据闸门指令作为一条额外 user 追加在
                // 历史末尾（历史最后一条本来就是 user）、崩溃取证加在 tool_result 之后。
                // 只合并 TOOL→user 不够，所以这里按 role 一律合并。
                if (last != null && lastRole == role) {
                    val merged = buildJsonArray {
                        (last["content"] as? JsonArray)?.forEach { add(it) }
                        content.forEach { add(it) }
                    }
                    collected[collected.size - 1] = buildJsonObject {
                        put("role", role)
                        put("content", merged)
                    }
                } else {
                    collected.add(buildJsonObject { put("role", role); put("content", content) })
                }
            }
            collected.forEach { add(it) }
        }

        if (tools.isNotEmpty()) {
            putJsonArray("tools") {
                tools.forEachIndexed { index, t ->
                    add(
                        buildJsonObject {
                            put("name", t.name)
                            put("description", t.description)
                            put("input_schema", t.parametersJson)
                            // 工具定义整块很大且每步不变：加缓存断点（最后一项即可覆盖整块）
                            if (index == tools.lastIndex) {
                                putJsonObject("cache_control") { put("type", "ephemeral") }
                            }
                        },
                    )
                }
            }
        }
    }.toString()

    private fun mapContent(m: LlmMessage, replayThinking: Boolean): JsonArray = buildJsonArray {
        when {
            // 工具结果 → tool_result 块
            m.role == Role.TOOL -> {
                add(
                    buildJsonObject {
                        put("type", "tool_result")
                        put("tool_use_id", m.toolCallId ?: "")
                        put("content", m.content ?: "")
                    },
                )
            }

            // 助手消息含工具调用 → thinking（仅开思考时原样回放）+ text + tool_use 块
            m.toolCalls.isNotEmpty() -> {
                // 官方要求：开扩展思考 + 工具调用时，必须把上一轮的 thinking 块（含 signature）
                // 原样按顺序带回，否则下一次请求 400（2026-10 协议审计 P0-1）。
                if (replayThinking) {
                    thinkingBlocks(m.providerState).forEach { add(it) }
                }
                m.content?.takeIf { it.isNotBlank() }?.let {
                    add(buildJsonObject { put("type", "text"); put("text", it) })
                }
                m.toolCalls.forEach { tc ->
                    add(
                        buildJsonObject {
                            put("type", "tool_use")
                            put("id", tc.id)
                            put("name", tc.name)
                            put("input", parseArgs(tc.arguments))
                        },
                    )
                }
            }

            // 带图片的用户消息
            m.imagesBase64.isNotEmpty() -> {
                m.imagesBase64.forEach { b64 ->
                    add(
                        buildJsonObject {
                            put("type", "image")
                            putJsonObject("source") {
                                put("type", "base64")
                                put("media_type", "image/jpeg")
                                put("data", b64)
                            }
                        },
                    )
                }
                m.content?.takeIf { it.isNotBlank() }?.let {
                    add(buildJsonObject { put("type", "text"); put("text", it) })
                }
            }

            else -> {
                add(buildJsonObject { put("type", "text"); put("text", m.content ?: "") })
            }
        }
    }

    /** 工具参数是 JSON 字符串，需转成对象放进 input 字段。 */
    private fun parseArgs(raw: String): JsonObject = try {
        (jsonParser.parseToJsonElement(raw.ifBlank { "{}" }) as? JsonObject) ?: JsonObject(emptyMap())
    } catch (t: Throwable) {
        JsonObject(emptyMap())
    }

    /**
     * 解析上一轮落库的 thinking 块（[LlmMessage.providerState]，JSON 数组字符串）。
     * 解析失败返回空（宁可少回传，也不要让整轮请求崩掉）。
     */
    internal fun thinkingBlocks(raw: String?): List<JsonObject> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            (jsonParser.parseToJsonElement(raw) as? JsonArray)
                ?.mapNotNull { it as? JsonObject }
                .orEmpty()
                .filter { (it["type"] as? JsonPrimitive)?.content in setOf("thinking", "redacted_thinking") }
        } catch (t: Throwable) {
            emptyList()
        }
    }

    private val jsonParser = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    /** 从错误响应体提取可读信息。 */
    fun extractError(body: String): String {
        if (body.isBlank()) return "（无响应体）"
        return try {
            val root = jsonParser.parseToJsonElement(body) as? JsonObject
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

    /** 非流式响应取文本。 */
    fun extractNonStreamText(body: String): String = try {
        val root = jsonParser.parseToJsonElement(body) as? JsonObject
        val content = root?.get("content") as? JsonArray
        content?.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            if ((obj["type"] as? JsonPrimitive)?.content == "text") {
                (obj["text"] as? JsonPrimitive)?.content
            } else {
                null
            }
        }?.joinToString("").orEmpty()
    } catch (t: Throwable) {
        ""
    }
}
