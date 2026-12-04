package com.mobileagent.llm.anthropic

import com.mobileagent.llm.LlmConfig
import com.mobileagent.llm.LlmException
import com.mobileagent.llm.LlmMessage
import com.mobileagent.llm.StreamEvent
import com.mobileagent.llm.LlmToolDef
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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Anthropic Messages API 客户端（Claude 原生协议）。 */
@Singleton
class AnthropicClient @Inject constructor(
    private val json: Json,
    private val http: OkHttpClient,
) {

    fun streamChat(
        config: LlmConfig,
        messages: List<LlmMessage>,
        tools: List<LlmToolDef>,
    ): Flow<StreamEvent> = flow {
        val body = AnthropicMapper.buildRequestBody(
            config.model,
            messages,
            tools,
            stream = true,
            thinkingBudget = com.mobileagent.llm.ModelCapabilities.thinkingBudgetFor(config.model, config.effort),
            oauthIdentity = config.oauth,
        )
        // executeCancellable：取消时立即断开连接，思考期间点「停止」也能马上生效
        http.newCall(buildRequest(config, body)).executeCancellable { resp ->
            val responseBody = resp.body ?: throw LlmException("响应体为空")
            if (!resp.isSuccessful) {
                val errText = runCatching { responseBody.string() }.getOrDefault("")
                throw LlmException("HTTP ${resp.code}: ${AnthropicMapper.extractError(errText)}")
            }
            val accumulator = AnthropicStreamAccumulator(json)
            val source = responseBody.source()
            // 终止标记（2026-10 审计 P1-2）：官方是 message_stop；兼容中转可能用 [DONE]。
            // 两者都没有就说明流被中途切断（半截回答/半截 tool_use 参数）→ 抛可重试错误。
            var sawDone = false
            while (true) {
                currentCoroutineContext().ensureActive()
                val line = source.readUtf8Line() ?: break
                // 读到上游任何一行就发心跳：看门狗据此判断"链路还活着"，
                // 而不是只看"模型有没有吐字"（否则 keep-alive / 只有 role 的帧会被误判成断线）
                emit(StreamEvent.Heartbeat)
                if (!line.startsWith("data:")) continue
                val payload = line.removePrefix("data:").trim()
                if (payload.isEmpty()) continue
                // Some Anthropic-compatible gateways use the OpenAI sentinel and keep
                // the connection open afterwards. End the stream immediately.
                if (payload == "[DONE]") {
                    sawDone = true
                    break
                }
                val deltas = accumulator.onEventDeltas(payload)
                deltas.text?.takeIf { it.isNotEmpty() }?.let { emit(StreamEvent.TextDelta(it)) }
                deltas.thinking?.takeIf { it.isNotEmpty() }?.let { emit(StreamEvent.ThinkingDelta(it)) }
            }
            val completed = accumulator.build()
            if (!sawDone && !accumulator.sawTerminalEvent()) {
                throw com.mobileagent.llm.LlmStreamIncompleteException(
                    "流在上游终止事件（message_stop）之前中断（Anthropic）：已收到 " +
                        completed.fullText.length + " 字文本、" + completed.toolCalls.size +
                        " 个工具调用（未执行，可重试）。",
                )
            }
            emit(completed)
        }
    }.flowOn(Dispatchers.IO)

    /** 非流式补全（用于上下文压缩等短任务）。 */
    suspend fun complete(config: LlmConfig, messages: List<LlmMessage>): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = AnthropicMapper.buildRequestBody(
                    config.model,
                    messages,
                    emptyList(),
                    stream = false,
                    maxTokens = 4096,
                    oauthIdentity = config.oauth,
                )
                http.newCall(buildRequest(config, body)).executeCancellable { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        throw LlmException("HTTP ${resp.code}: ${AnthropicMapper.extractError(text)}")
                    }
                    AnthropicMapper.extractNonStreamText(text).ifBlank { throw LlmException("模型返回了空内容") }
                }
            }
        }

    private fun buildRequest(config: LlmConfig, bodyJson: String): Request {
        val url = anthropicMessagesUrl(config.baseUrl)
        val builder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("anthropic-version", "2023-06-01")
            .post(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (config.oauth) {
            // 订阅账号（Claude Code OAuth）：Bearer + beta 头，不能用 x-api-key
            builder.header("Authorization", "Bearer ${config.apiKey}")
            builder.header("anthropic-beta", com.mobileagent.data.remote.ClaudeOAuth.BETA_HEADER)
        } else if (config.apiKey.isNotBlank()) {
            builder.header("x-api-key", config.apiKey)
        }
        config.extraHeaders.forEach { (name, value) -> builder.header(name, value) }
        return try {
            builder.build()
        } catch (t: IllegalArgumentException) {
            throw LlmException("Base URL 无效：$url")
        }
    }
}

/** Normalizes both Anthropic's host URL and an already versioned endpoint. */
internal fun anthropicMessagesUrl(baseUrl: String): String {
    val base = baseUrl.trim().trimEnd('/')
    if (base.isEmpty()) throw LlmException("Base URL 未配置")
    return when {
        base.endsWith("/messages") -> base
        base.endsWith("/v1") -> "$base/messages"
        else -> "$base/v1/messages"
    }
}
