package com.mobileagent.llm.openai

import com.mobileagent.llm.LlmConfig
import com.mobileagent.llm.LlmException
import com.mobileagent.llm.LlmMessage
import com.mobileagent.llm.LlmToolDef
import com.mobileagent.llm.Role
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
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** OpenAI 兼容接口客户端：真 SSE 流式 + tool_calls 增量解析，另提供非流式一次性补全。 */
@Singleton
class OpenAiClient @Inject constructor(
    private val json: Json,
    private val http: OkHttpClient,
) {

    fun streamChat(
        config: LlmConfig,
        messages: List<LlmMessage>,
        tools: List<LlmToolDef>,
    ): Flow<StreamEvent> = flow {
        // OpenAI 官方流式默认不返回 usage，必须带 stream_options.include_usage；
        // 个别严格的中转/兼容端点不认这个字段 → 400 时去掉重试一次（协议审计 P1-1）。
        var includeUsage = true
        while (true) {
            val body = OpenAiMapper.buildRequestBody(
                config.model,
                messages,
                tools,
                stream = true,
                // 只有模型真正支持时才发送该字段，避免端点报错
                reasoningEffort = com.mobileagent.llm.ModelCapabilities.wireEffortFor(config.model, config.effort),
                includeUsage = includeUsage,
                maxTokens = com.mobileagent.llm.ModelCapabilities.maxOutputTokensFor(config.model),
            )
            var retryWithoutUsage = false
            // executeCancellable：取消时立即断开连接，模型思考期间点「停止」也能马上生效
            http.newCall(buildRequest(config, body)).executeCancellable { resp ->
                val responseBody = resp.body ?: throw LlmException("响应体为空")
                if (!resp.isSuccessful) {
                    val errText = runCatching { responseBody.string() }.getOrDefault("")
                    if (includeUsage && resp.code == 400 &&
                        (errText.contains("stream_options", ignoreCase = true) ||
                            errText.contains("include_usage", ignoreCase = true))
                    ) {
                        retryWithoutUsage = true
                        return@executeCancellable
                    }
                    throw LlmException("HTTP ${resp.code}: ${OpenAiMapper.extractErrorMessage(errText)}")
                }
                val accumulator = OpenAiStreamAccumulator(json)
                val source = responseBody.source()
                // 终止标记（2026-10 审计 P1-2）：[DONE] 是 OpenAI 的强终止信号；
                // 部分兼容端点只发 finish_reason 不发 [DONE]，由 accumulator.sawTerminalEvent() 兜底。
                // 两者都没有 = 连接被中途切断（半截回答/半截工具参数）→ 抛可重试错误，绝不当成功。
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
                    if (payload == "[DONE]") {
                        sawDone = true
                        break
                    }
                    val (textDelta, thinkingDelta) = accumulator.onChunkFull(payload)
                    thinkingDelta?.let { emit(StreamEvent.ThinkingDelta(it)) }
                    if (!textDelta.isNullOrEmpty()) emit(StreamEvent.TextDelta(textDelta))
                }
                val completed = accumulator.build()
                if (!sawDone && !accumulator.sawTerminalEvent()) {
                    throw com.mobileagent.llm.LlmStreamIncompleteException(
                        "流在上游终止标记（[DONE]/finish_reason）之前中断（OpenAI 兼容端点）：已收到 " +
                            completed.fullText.length + " 字文本、" + completed.toolCalls.size +
                            " 个工具调用（未执行，可重试）。",
                    )
                }
                emit(completed)
            }
            if (retryWithoutUsage) {
                includeUsage = false
                continue
            }
            return@flow
        }
    }.flowOn(Dispatchers.IO)

    /** 非流式一次性补全（用于上下文压缩、标题生成等短任务）。 */
    suspend fun complete(
        config: LlmConfig,
        messages: List<LlmMessage>,
        temperature: Double? = null,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val body = OpenAiMapper.buildRequestBody(config.model, messages, emptyList(), stream = false)
            http.newCall(buildRequest(config, body)).executeCancellable { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw LlmException("HTTP ${resp.code}: ${OpenAiMapper.extractErrorMessage(text)}")
                }
                val content = OpenAiMapper.extractNonStreamContent(json, text)
                if (content.isBlank()) throw LlmException("模型返回了空内容")
                content
            }
        }
    }

    /** 设置页「测试连接」用：非流式发一条最短消息。 */
    suspend fun testConnection(config: LlmConfig): Result<String> {
        val result = complete(config, listOf(LlmMessage(Role.USER, "ping")))
        return result.map { "连接成功：" + it.take(80) }
    }

    private fun buildRequest(config: LlmConfig, bodyJson: String): Request {
        val url = endpoint(config.baseUrl)
        val builder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .post(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (config.apiKey.isNotBlank()) {
            builder.header("Authorization", "Bearer ${config.apiKey}")
        }
        config.extraHeaders.forEach { (name, value) -> builder.header(name, value) }
        return try {
            builder.build()
        } catch (t: IllegalArgumentException) {
            throw LlmException("Base URL 无效：$url")
        }
    }

    private fun endpoint(baseUrl: String): String {
        val base = baseUrl.trim().trimEnd('/')
        if (base.isEmpty()) throw LlmException("Base URL 未配置")
        return if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
    }
}
