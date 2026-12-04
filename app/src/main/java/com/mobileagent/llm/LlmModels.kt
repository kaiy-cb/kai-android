package com.mobileagent.llm

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

enum class Role(val wire: String) {
    SYSTEM("system"),
    USER("user"),
    ASSISTANT("assistant"),
    TOOL("tool"),
}

@Serializable
data class LlmToolCall(
    val id: String,
    val name: String,
    /** 模型返回的原始 JSON 参数字符串 */
    val arguments: String,
    /**
     * Gemini 3 的 thought signature：工具回环时必须原样带回 functionCall，
     * 否则官方会 400 / 推理链断裂（2026-10 协议审计 P0-2）。
     */
    val thoughtSignature: String? = null,
)

data class LlmMessage(
    val role: Role,
    val content: String? = null,
    val toolCalls: List<LlmToolCall> = emptyList(),
    val toolCallId: String? = null,
    /** 工具名（Anthropic/Gemini 的原生协议需要它来标识工具结果对应的函数） */
    val toolName: String? = null,
    val imagesBase64: List<String> = emptyList(),
    /**
     * 协议私有状态（原样存、原样回放）：
     * - Anthropic：assistant 消息里的 thinking / redacted_thinking 块（含 signature），
     *   JSON 数组字符串。开思考 + 工具调用时官方要求必须回传（否则 400）。
     * - 其它协议暂时不用；以后 Responses 的 reasoning item 也放这里。
     */
    val providerState: String? = null,
)

data class LlmToolDef(
    val name: String,
    val description: String,
    val parametersJson: JsonObject,
)

data class LlmConfig(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val protocol: ProviderProtocol = ProviderProtocol.OPENAI,
    /** 推理强度档位；实际发送形式由各协议客户端按模型能力决定 */
    val effort: ReasoningEffort = ReasoningEffort.DEFAULT,
    /**
     * 订阅账号 OAuth（2026-11-04 P2）：true 时 Anthropic 客户端改用
     * `Authorization: Bearer` + beta 头 + 身份 system 块（Claude Code 订阅 token 要求）；
     * OpenAI Responses 客户端在 true 时改走 ChatGPT Codex 后端的订阅鉴权头。
     * 此时 [apiKey] 字段承载的是 access token（不是 API Key）。
     */
    val oauth: Boolean = false,
    /** ChatGPT 订阅账号 ID（access token JWT 里的 chatgpt_account_id）；Codex 后端要求。 */
    val chatgptAccountId: String = "",
    /** 额外请求头（订阅账号适配器用：Copilot 的 Copilot-Integration-Id / Editor-Version 等）。 */
    val extraHeaders: Map<String, String> = emptyMap(),
    /** Gemini CLI（Code Assist）的 Google Cloud 项目 id（loadCodeAssist 获取）。 */
    val codeAssistProject: String = "",
)

sealed interface StreamEvent {
    data class TextDelta(val text: String) : StreamEvent

    /** 模型的思考增量（DeepSeek reasoning_content / Claude thinking / Gemini thought 等） */
    data class ThinkingDelta(val text: String) : StreamEvent

    /**
     * 心跳：上游**任何一个字节**到达就发一次，不代表有内容。
     *
     * 为什么需要它：SSE 里有大量"有数据但产不出内容"的帧（只有 role 的首帧、keep-alive、
     * 空 delta、只有 finish_reason 的尾帧）。以前看门狗只在"吐出文本/思考"时续命，
     * 于是这些帧全被当成"连接没响应"——真机事故：任务跑得好好的，60 秒后突然被扣上
     * 「上游没有任何数据返回」掐掉，用户以为供应商坏了。
     */
    data object Heartbeat : StreamEvent

    /** 静默后自动重连（还没收到过任何内容，重发不会重复副作用）。 */
    data class SilentRetry(val attempt: Int) : StreamEvent

    data class Completed(
        val fullText: String,
        val toolCalls: List<LlmToolCall>,
        val finishReason: String?,
        val promptTokens: Int? = null,
        val completionTokens: Int? = null,
        /** 命中上下文缓存的 token 数（prompt 的一部分）；端点未提供时为 null */
        val cachedTokens: Int? = null,
        /** 完整思考链文本；端点未输出思考时为 null */
        val fullThinking: String? = null,
        /**
         * 协议私有状态（原样透传回下一轮）：目前是 Anthropic 的 thinking 块 JSON。
         * 与 [LlmMessage.providerState] 同一套语义。
         */
        val providerState: String? = null,
    ) : StreamEvent
}

/**
 * 模型调用异常。
 *
 * [httpStatus] 带上 HTTP 状态码（有的话）：多 Key 自动切换靠它判断"该不该换 Key"，
 * 不再从报错文案里猜。旧调用点没传也兼容（KeyFailoverPolicy 会退回解析 "HTTP xxx"）。
 */
open class LlmException(
    message: String,
    cause: Throwable? = null,
    val httpStatus: Int? = null,
) : Exception(message, cause)
