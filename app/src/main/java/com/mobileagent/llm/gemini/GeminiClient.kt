package com.mobileagent.llm.gemini

import com.mobileagent.llm.LlmConfig
import com.mobileagent.llm.LlmException
import com.mobileagent.llm.LlmMessage
import com.mobileagent.llm.LlmToolCall
import com.mobileagent.llm.LlmToolDef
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Google Gemini 客户端（generateContent 原生协议，SSE 流式）。
 *
 * 工具调用在 parts.functionCall 中一次性到达（args 是完整对象，非分片字符串）。
 */
@Singleton
class GeminiClient @Inject constructor(
    private val json: Json,
    private val http: OkHttpClient,
) {

    fun streamChat(
        config: LlmConfig,
        messages: List<LlmMessage>,
        tools: List<LlmToolDef>,
    ): Flow<StreamEvent> = flow {
        // Gemini 2.5 用 thinkingBudget（数值），3.x+ 改用 thinkingLevel（枚举）
        val caps = com.mobileagent.llm.ModelCapabilities
        val usesLevel = caps.geminiUsesThinkingLevel(config.model)
        val budget = if (usesLevel) null else caps.thinkingBudgetFor(config.model, config.effort)
        // 思考 token 也计入输出上限：上限必须大于思考预算，否则官方会报参数错误
        val maxOutput = caps.maxOutputTokensFor(config.model).let { base ->
            if (budget != null) maxOf(base, budget + 8192) else base
        }
        val body = GeminiMapper.buildRequestBody(
            messages = messages,
            tools = tools,
            thinkingBudget = budget,
            thinkingLevel = if (usesLevel) caps.geminiThinkingLevel(config.effort) else null,
            maxOutputTokens = maxOutput,
        )
        val requestBody = wrapCodeAssistIfNeeded(config, body)
        // executeCancellable：取消时立即断开连接，思考期间点「停止」也能马上生效
        http.newCall(buildRequest(config, requestBody, stream = true)).executeCancellable { resp ->
            val responseBody = resp.body ?: throw LlmException("响应体为空")
            if (!resp.isSuccessful) {
                val errText = runCatching { responseBody.string() }.getOrDefault("")
                throw LlmException("HTTP ${resp.code}: ${GeminiMapper.extractError(errText)}")
            }

            val text = StringBuilder()
            val thinking = StringBuilder()
            val toolCalls = ArrayList<LlmToolCall>()
            val toolCallIds = HashMap<String, String>()
            var finishReason: String? = null
            var promptTokens: Int? = null
            var completionTokens: Int? = null
            var cachedTokens: Int? = null

            val source = responseBody.source()
            // 终止标记（2026-10 审计 P1-2）：Gemini 的正常终止是 candidate.finishReason；
            // 部分兼容网关用 [DONE]。两者都没有 = 流被中途切断 → 抛可重试错误，不要当成功。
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

                val root = try {
                    json.parseToJsonElement(payload) as? JsonObject
                } catch (t: Throwable) {
                    null
                } ?: continue
                // Gemini CLI（Code Assist）每帧再包一层 {"response": {...}}：先拆包
                val frame = (root["response"] as? JsonObject) ?: root

                (frame["usageMetadata"] as? JsonObject)?.let { usage ->
                    promptTokens = (usage["promptTokenCount"] as? JsonPrimitive)?.intOrNull ?: promptTokens
                    completionTokens = (usage["candidatesTokenCount"] as? JsonPrimitive)?.intOrNull
                        ?: completionTokens
                    cachedTokens = (usage["cachedContentTokenCount"] as? JsonPrimitive)?.intOrNull
                        ?: cachedTokens
                }

                val candidate = (frame["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject ?: continue
                (candidate["finishReason"] as? JsonPrimitive)?.content?.let { finishReason = it }

                val parts = ((candidate["content"] as? JsonObject)?.get("parts") as? JsonArray) ?: continue
                for (el in parts) {
                    val part = el as? JsonObject ?: continue
                    val isThought = (part["thought"] as? JsonPrimitive)?.content == "true"
                    (part["text"] as? JsonPrimitive)?.content?.takeIf { it.isNotEmpty() }?.let {
                        if (isThought) {
                            // Gemini 的思考摘要（thought=true 的 text part）
                            thinking.append(it)
                            emit(StreamEvent.ThinkingDelta(it))
                        } else {
                            text.append(it)
                            emit(StreamEvent.TextDelta(it))
                        }
                    }
                    val fc = part["functionCall"] as? JsonObject
                    if (fc != null) {
                        val name = (fc["name"] as? JsonPrimitive)?.content
                        if (!name.isNullOrBlank()) {
                            val argsEl = fc["args"]
                            val argsJson = argsEl?.toString() ?: "{}"
                            val id = "call_${name}_${toolCalls.size}"
                            // Gemini 3 的 thought signature：必须随 functionCall 原样带回下一轮
                            //（缺失会 400 / 推理链断裂）。兼容 camelCase 与 snake_case 两种写法。
                            val signature = (part["thoughtSignature"] as? JsonPrimitive)?.content
                                ?: (part["thought_signature"] as? JsonPrimitive)?.content
                            toolCalls.add(
                                LlmToolCall(
                                    id = id,
                                    name = name,
                                    arguments = argsJson,
                                    thoughtSignature = signature?.takeIf { it.isNotBlank() },
                                ),
                            )
                            toolCallIds[name] = id
                        }
                    }
                }
            }

            if (finishReason.isNullOrBlank() && !sawDone) {
                throw com.mobileagent.llm.LlmStreamIncompleteException(
                    "流在上游终止事件（finishReason）之前中断（Gemini）：已收到 " + text.length +
                        " 字文本、" + toolCalls.size + " 个工具调用（未执行，可重试）。",
                )
            }

            emit(
                StreamEvent.Completed(
                    fullText = text.toString(),
                    toolCalls = toolCalls,
                    finishReason = finishReason,
                    promptTokens = promptTokens,
                    completionTokens = completionTokens,
                    cachedTokens = cachedTokens,
                    fullThinking = thinking.toString().takeIf { it.isNotEmpty() },
                ),
            )
        }
    }.flowOn(Dispatchers.IO)

    suspend fun complete(config: LlmConfig, messages: List<LlmMessage>): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val body = GeminiMapper.buildRequestBody(messages, emptyList())
                val requestBody = wrapCodeAssistIfNeeded(config, body)
                http.newCall(buildRequest(config, requestBody, stream = false)).executeCancellable { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        throw LlmException("HTTP ${resp.code}: ${GeminiMapper.extractError(text)}")
                    }
                    // Code Assist 非流式响应同样包一层 {"response": {...}}
                    val unwrapped = if (config.protocol == com.mobileagent.llm.ProviderProtocol.GEMINI_CODE_ASSIST) {
                        unwrapCodeAssist(text)
                    } else {
                        text
                    }
                    GeminiMapper.extractNonStreamText(unwrapped).ifBlank { throw LlmException("模型返回了空内容") }
                }
            }
        }

    private fun buildRequest(config: LlmConfig, bodyJson: String, stream: Boolean): Request {
        val base = config.baseUrl.trim().trimEnd('/')
        val model = config.model.trim()
        if (model.isEmpty()) throw LlmException("模型名未配置")
        val method = if (stream) "streamGenerateContent?alt=sse" else "generateContent"
        val codeAssist = config.protocol == com.mobileagent.llm.ProviderProtocol.GEMINI_CODE_ASSIST
        val url = when {
            base.contains(":generateContent") || base.contains(":streamGenerateContent") -> base
            codeAssist -> "$base:$method"
            else -> "$base/models/$model:$method"
        }
        val builder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .post(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (config.oauth) {
            // Gemini CLI 订阅账号：Bearer OAuth token（不是 API Key）
            builder.header("Authorization", "Bearer ${config.apiKey}")
        } else if (config.apiKey.isNotBlank()) {
            builder.header("x-goog-api-key", config.apiKey)
        }
        config.extraHeaders.forEach { (name, value) -> builder.header(name, value) }
        return try {
            builder.build()
        } catch (t: IllegalArgumentException) {
            throw LlmException("Base URL 无效：$url")
        }
    }

    /** Code Assist 请求：Gemini 原生 body 外面包一层 {model, project, request}。 */
    private fun wrapCodeAssistIfNeeded(config: LlmConfig, bodyJson: String): String {
        if (config.protocol != com.mobileagent.llm.ProviderProtocol.GEMINI_CODE_ASSIST) return bodyJson
        val inner = runCatching { json.parseToJsonElement(bodyJson) as? JsonObject }.getOrNull()
            ?: return bodyJson
        return kotlinx.serialization.json.buildJsonObject {
            put("model", config.model)
            if (config.codeAssistProject.isNotBlank()) {
                put("project", config.codeAssistProject)
            }
            put("request", inner)
        }.toString()
    }

    /** Code Assist 非流式响应：{"response":{...}} → {...}。 */
    private fun unwrapCodeAssist(text: String): String {
        val root = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return text
        val inner = root["response"] as? JsonObject ?: return text
        return inner.toString()
    }
}
