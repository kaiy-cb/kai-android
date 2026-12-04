package com.mobileagent.llm

import com.mobileagent.llm.anthropic.AnthropicClient
import com.mobileagent.llm.gemini.GeminiClient
import com.mobileagent.llm.openai.OpenAiClient
import com.mobileagent.llm.responses.OpenAiResponsesClient
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withTimeout

/**
 * 按供应商协议分发到对应客户端：
 * OpenAI 兼容（DeepSeek/智谱/Kimi/通义/xAI/OpenRouter/Ollama…）、
 * OpenAI Responses（/v1/responses，Codex 同款）、Anthropic（Claude）、Gemini。
 */
@Singleton
class LlmDispatcher @Inject constructor(
    private val openAi: OpenAiClient,
    private val responses: OpenAiResponsesClient,
    private val anthropic: AnthropicClient,
    private val gemini: GeminiClient,
) {

    fun streamChat(
        config: LlmConfig,
        messages: List<LlmMessage>,
        tools: List<LlmToolDef>,
    ): Flow<StreamEvent> {
        // 2026-10-28 用户要求放松网页/链接风控：不再拦公网明文 http 的模型地址
        //（自建中转站常用 http；用户明确选择"别多管"）。协议错误由实际请求给出可执行提示。
        return when (config.protocol) {
            ProviderProtocol.OPENAI -> openAi.streamChat(config, messages, tools)
            ProviderProtocol.OPENAI_RESPONSES -> responses.streamChat(config, messages, tools)
            ProviderProtocol.ANTHROPIC -> anthropic.streamChat(config, messages, tools)
            ProviderProtocol.GEMINI -> gemini.streamChat(config, messages, tools)
            ProviderProtocol.GEMINI_CODE_ASSIST -> gemini.streamChat(config, messages, tools)
        }
            // 上游静默（连接死了/网络卡住）：**3 分钟**没动静且一个字都没吐才重发。
            // 2026-11-05 真机反馈：大上下文/推理模型首字节可能超过 1 分钟，原来 60s 就重连，
            // 会把“模型还在思考”误判成断线，反复重连后 5 分钟总死线一到就整步失败。
            // 静默 5 分钟才硬停（有心跳但没内容同样按这个窗口兜底）。
            // 2026-11-05 用户反馈：兜底重试太早放弃。改成 Codex 风格：
            // 每次静默最多等 180 秒，最多重试 5 次（首轮 + 5 次重连）；都没拿到内容才停。
            // 每次尝试都发出 SilentRetry，界面可看到“正在重连”，不是直接报失败。
            .withSilenceGuard(retryAfterMs = 180_000L, hardStopMs = 180_000L, maxRetries = 5)
            // 整体死线（审计 P1-6）：5 次重试 × 180s ≈ 15 分钟；给 20 分钟兜死连接/无限慢流。
            .withOverallDeadline(STREAM_DEADLINE_MS)
    }

    suspend fun complete(config: LlmConfig, messages: List<LlmMessage>): Result<String> {
        return try {
            withTimeout(COMPLETE_DEADLINE_MS) {
                when (config.protocol) {
                    ProviderProtocol.OPENAI -> openAi.complete(config, messages)
                    ProviderProtocol.OPENAI_RESPONSES -> responses.complete(config, messages)
                    ProviderProtocol.ANTHROPIC -> anthropic.complete(config, messages)
                    ProviderProtocol.GEMINI -> gemini.complete(config, messages)
                    ProviderProtocol.GEMINI_CODE_ASSIST -> gemini.complete(config, messages)
                }
            }
        } catch (t: TimeoutCancellationException) {
            Result.failure(
                LlmDeadlineException(
                    "单次模型请求超过 ${COMPLETE_DEADLINE_MS / 1000} 秒仍未返回" +
                        "（摘要/标题/需求理解这类辅助请求）。可以重试或继续。",
                ),
            )
        }
    }

    /**
     * 「测试连接」：真的发一次最小模型请求（不是只 ping 地址）。
     *
     * 2026-11-04 用户追问"订阅接的到底能不能用"：只验证登录成功不算数，
     * 必须用真实凭证走完整协议（含 OAuth 头/Code Assist 包装/OpenCode 会话头）拿到模型回复才算通。
     * 订阅账号与普通 Key 共用这一条链路。
     */
    suspend fun testConnection(config: LlmConfig): Result<String> =
        complete(config, listOf(LlmMessage(Role.USER, "ping"))).map { reply ->
            "连接成功：" + reply.trim().take(80)
        }

    companion object {
        /** 单步生成的总上限（含静默重连）：15 分钟。 */
        const val STREAM_DEADLINE_MS = 1_200_000L

        /** 非流式辅助请求的总上限：3 分钟。 */
        const val COMPLETE_DEADLINE_MS = 180_000L
    }
}
