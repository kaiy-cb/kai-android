package com.mobileagent.llm.responses

import com.mobileagent.llm.LlmConfig
import com.mobileagent.llm.LlmException
import com.mobileagent.llm.LlmMessage
import com.mobileagent.llm.LlmToolCall
import com.mobileagent.llm.StreamEvent
import com.mobileagent.llm.executeCancellable
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * OpenAI Responses API 客户端（/v1/responses，Codex CLI 同款协议）。
 *
 * 流式事件按 output_item 组织：文本走 response.output_text.delta 增量下发，
 * 工具调用走 function_call 条目 + function_call_arguments.delta 参数分片。
 * 最终结果以 response.completed 事件里的完整 response 对象为准（更可靠）。
 */
@Singleton
class OpenAiResponsesClient @Inject constructor(
    private val json: Json,
    private val http: OkHttpClient,
) {

    fun streamChat(
        config: LlmConfig,
        messages: List<LlmMessage>,
        tools: List<com.mobileagent.llm.LlmToolDef>,
    ): Flow<StreamEvent> = flow {
        val body = ResponsesMapper.buildRequestBody(
            config.model,
            messages,
            tools,
            stream = true,
            reasoningEffort = com.mobileagent.llm.ModelCapabilities.wireEffortFor(config.model, config.effort),
            maxOutputTokens = com.mobileagent.llm.ModelCapabilities.maxOutputTokensFor(config.model),
        )
        // executeCancellable：取消时立即断开连接，思考期间点「停止」也能马上生效
        http.newCall(buildRequest(config, body)).executeCancellable { resp ->
            val responseBody = resp.body ?: throw LlmException("响应体为空")
            if (!resp.isSuccessful) {
                val errText = runCatching { responseBody.string() }.getOrDefault("")
                throw LlmException("HTTP ${resp.code}: ${ResponsesMapper.extractErrorMessage(errText)}")
            }
            val source = responseBody.source()

            // ---- 增量状态（用于流式展示；最终结果以 completed 为准） ----
            var streamedText = StringBuilder()
            val streamedThinking = StringBuilder()
            val streamedCalls = ArrayList<LlmToolCall>()
            // A response can stream several function calls in parallel. Keep both the
            // public call id and the protocol item id mapped to the same list slot so
            // argument deltas never get appended to whichever call happened to be last.
            val callIndexes = HashMap<String, Int>()
            var lastCallId: String? = null
            var completed: ResponsesMapper.Extracted? = null
            // 终止标记（2026-10 审计 P1-2）：Responses 的正常终止是 response.completed；
            // 部分中转用 [DONE]。两者都没有 = 流被中途切断 → 抛可重试错误，不要当成功。
            var sawCompleted = false
            var sawDone = false
            // response.incomplete（输出被 max_output_tokens 截断）：交给 AgentLoop 走"从断点继续"
            var terminalIncomplete = false

            while (true) {
                currentCoroutineContext().ensureActive()
                val line = source.readUtf8Line() ?: break
                // 读到上游任何一行就发心跳：看门狗据此判断"链路还活着"，
                // 而不是只看"模型有没有吐字"（否则 keep-alive / 只有 role 的帧会被误判成断线）
                emit(StreamEvent.Heartbeat)
                if (!line.startsWith("data:")) continue
                val payload = line.removePrefix("data:").trim()
                if (payload.isEmpty()) continue
                // 部分中转站以 [DONE] 结束流：必须 break，否则在 keep-alive 连接上永远等待
                if (payload == "[DONE]") {
                    sawDone = true
                    break
                }
                val type = ResponsesMapper.eventType(payload) ?: continue

                when (type) {
                    "response.output_text.delta" -> {
                        val delta = jsonField(payload, "delta") ?: continue
                        streamedText.append(delta)
                        emit(StreamEvent.TextDelta(delta))
                    }

                    // 思考摘要增量（模型 reasoning 的流式展示）
                    "response.reasoning_summary_text.delta" -> {
                        val delta = jsonField(payload, "delta") ?: continue
                        streamedThinking.append(delta)
                        emit(StreamEvent.ThinkingDelta(delta))
                    }

                    "response.output_item.added" -> {
                        val item = jsonObjectField(payload, "item") ?: continue
                        if ((item["type"] as? JsonPrimitive)?.content == "function_call") {
                            val callId = (item["call_id"] as? JsonPrimitive)?.content
                                ?: (item["id"] as? JsonPrimitive)?.content
                                ?: "call_${streamedCalls.size}"
                            val name = (item["name"] as? JsonPrimitive)?.content ?: continue
                            val args = (item["arguments"] as? JsonPrimitive)?.content ?: ""
                            val index = streamedCalls.size
                            streamedCalls.add(LlmToolCall(callId, name, args))
                            callIndexes[callId] = index
                            (item["id"] as? JsonPrimitive)?.content?.let { callIndexes[it] = index }
                            lastCallId = callId
                        }
                    }

                    "response.function_call_arguments.delta" -> {
                        val delta = jsonField(payload, "delta") ?: continue
                        val root = jsonObject(payload) ?: continue
                        val idx = findFunctionCallIndex(
                            callIndexes = callIndexes,
                            streamedCount = streamedCalls.size,
                            root = root,
                            lastCallId = lastCallId,
                        ) ?: continue
                        if (idx >= 0) {
                            streamedCalls[idx] = streamedCalls[idx].copy(arguments = streamedCalls[idx].arguments + delta)
                        }
                    }

                    "response.completed" -> {
                        ResponsesMapper.completedResponse(json, payload)?.let {
                            completed = ResponsesMapper.extractResponse(json, it)
                            sawCompleted = true
                        }
                    }

                    // 输出被上限截断：这不是错误，而是"该续写"——AgentLoop 按 finishReason=length 处理
                    "response.incomplete" -> {
                        terminalIncomplete = true
                        break
                    }

                    "response.failed" -> {
                        val resp = jsonObjectField(payload, "response")
                        val err = resp?.get("error") as? JsonObject
                        val msg = (err?.get("message") as? JsonPrimitive)?.content
                            ?: (resp?.get("status") as? JsonPrimitive)?.content
                            ?: "响应失败"
                        throw LlmException(msg)
                    }
                }
            }

            // 半截 EOF：既没有 completed 也没有 [DONE]（且不是 incomplete）→ 可重试错误
            if (!sawCompleted && !sawDone && !terminalIncomplete) {
                throw com.mobileagent.llm.LlmStreamIncompleteException(
                    "流在上游终止事件（response.completed）之前中断（Responses）：已收到 " +
                        streamedText.length + " 字文本、" + streamedCalls.size +
                        " 个工具调用（未执行，可重试）。",
                )
            }

            // 优先用 completed 事件里的权威结果；流中断时退回增量累积
            val final = completed ?: ResponsesMapper.Extracted(
                fullText = streamedText.toString(),
                toolCalls = streamedCalls.toList(),
            )
            val fullThinking = final.fullThinking
                ?: streamedThinking.toString().takeIf { it.isNotEmpty() }
            emit(
                StreamEvent.Completed(
                    fullText = final.fullText,
                    toolCalls = final.toolCalls,
                    // incomplete = 输出被 max_output_tokens 截断：映射成 length，
                    // 让 AgentLoop 的"从断点继续"逻辑生效（而不是当普通错误结束任务）
                    finishReason = if (terminalIncomplete) "length" else null,
                    promptTokens = final.promptTokens,
                    completionTokens = final.completionTokens,
                    cachedTokens = final.cachedTokens,
                    fullThinking = fullThinking,
                    // reasoning item（含 encrypted_content）原样带回下一轮（审计 P1-9）
                    providerState = final.providerState,
                ),
            )
        }
    }.flowOn(Dispatchers.IO)

    /** 非流式补全（上下文压缩等短任务）。 */
    suspend fun complete(config: LlmConfig, messages: List<LlmMessage>): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                // 压缩/标题这类辅助请求不需要推理链，别多付 token
                val body = ResponsesMapper.buildRequestBody(
                    config.model, messages, emptyList(), stream = false, includeReasoning = false,
                )
                http.newCall(buildRequest(config, body)).executeCancellable { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        throw LlmException("HTTP ${resp.code}: ${ResponsesMapper.extractErrorMessage(text)}")
                    }
                    val root = json.parseToJsonElement(text) as? JsonObject
                        ?: throw LlmException("响应不是合法 JSON")
                    ResponsesMapper.extractResponse(json, root).fullText
                        .ifBlank { throw LlmException("模型返回了空内容") }
                }
            }
        }

    private fun jsonField(payload: String, field: String): String? = try {
        (json.parseToJsonElement(payload) as? JsonObject)?.get(field)?.let {
            (it as? JsonPrimitive)?.content
        }
    } catch (t: Throwable) {
        null
    }

    private fun jsonObjectField(payload: String, field: String): JsonObject? = try {
        (json.parseToJsonElement(payload) as? JsonObject)?.get(field) as? JsonObject
    } catch (t: Throwable) {
        null
    }

    private fun jsonObject(payload: String): JsonObject? = try {
        json.parseToJsonElement(payload) as? JsonObject
    } catch (t: Throwable) {
        null
    }

    private fun buildRequest(config: LlmConfig, bodyJson: String): Request {
        val base = config.baseUrl.trim().trimEnd('/')
        if (base.isEmpty()) throw LlmException("Base URL 未配置")
        val url = if (base.endsWith("/responses")) base else "$base/responses"
        val builder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .post(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (config.apiKey.isNotBlank()) {
            builder.header("Authorization", "Bearer ${config.apiKey}")
        }
        if (config.oauth) {
            // ChatGPT/Codex 订阅账号（2026-11-04 P2）：Codex 后端要的订阅鉴权头
            builder.header("originator", com.mobileagent.data.remote.ChatGptOAuth.ORIGINATOR)
            builder.header("OpenAI-Beta", com.mobileagent.data.remote.ChatGptOAuth.BETA_HEADER)
            if (config.chatgptAccountId.isNotBlank()) {
                builder.header("chatgpt-account-id", config.chatgptAccountId)
            }
            builder.header("Accept", "text/event-stream")
        }
        config.extraHeaders.forEach { (name, value) -> builder.header(name, value) }
        return try {
            builder.build()
        } catch (t: IllegalArgumentException) {
            throw LlmException("Base URL 无效：$url")
        }
    }
}

/** Resolves a streamed argument delta to its function call without relying on arrival order. */
internal fun findFunctionCallIndex(
    callIndexes: Map<String, Int>,
    streamedCount: Int,
    root: JsonObject,
    lastCallId: String?,
): Int? {
    val explicitKey = sequenceOf("call_id", "item_id", "id")
        .mapNotNull { (root[it] as? JsonPrimitive)?.content }
        .firstOrNull()
    return explicitKey?.let { callIndexes[it] }
        ?: lastCallId?.let { callIndexes[it] }?.takeIf { streamedCount == 1 }
}
