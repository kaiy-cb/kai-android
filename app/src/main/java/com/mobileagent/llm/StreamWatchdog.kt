package com.mobileagent.llm

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.IOException

/** 上游静默超时：连一个事件都没收到，且超过了阈值。 */
class LlmSilenceException(message: String) : LlmException(message)

/** 只在发心跳、但迟迟没有真正内容：连接活着，但模型没有产出。 */
class LlmNoContentException(message: String) : LlmException(message)

/**
 * 流在上游**正常终止标记**到达之前 EOF（半截响应）。
 *
 * 为什么必须单独一个类型：SSE 连接被代理/网络切断时 `readUtf8Line()` 只是返回 null，
 * 旧实现会把"已经累积到一半的文本/工具参数"当成成功 Completed 落库（审计 2026-10 P1-2）：
 * 用户看到没有提示的截断回答，工具拿到半截 JSON 参数。现在协议层强制要求终止事件
 * （OpenAI `[DONE]`/finish_reason、Anthropic message_stop、Gemini finishReason、
 * Responses response.completed），缺失就抛这个可重试错误：
 * 没产出过内容 → 看门狗重连；已产出 → AgentLoop 走"保留半截 + 提示继续"。
 */
class LlmStreamIncompleteException(message: String) : LlmException(message)

/** 单步模型请求超过整体死线（不是"没响应"，而是"总时长到了"）。 */
class LlmDeadlineException(message: String) : LlmException(message)

/**
 * 「上游长时间一个字节都不回」的看门狗 + 自动重试。
 *
 * 真机事故（两个方向都踩过）：
 * 1. **误杀**：看门狗原来只在"吐出文本/思考"时续命，而 SSE 里大量帧有数据但没内容
 *    （只有 role 的首帧、keep-alive、空 delta、只有 finish_reason 的尾帧）。于是好好的连接
 *    被判成"没响应"，任务跑着跑着被掐掉，用户还以为供应商坏了。现在 [StreamEvent.Heartbeat]
 *    ——**上游任何一个字节到达就续命**。
 * 2. **掐死不救**：静默只重发一次，再静默就直接结束整个任务。现在：
 *    ① 只要还没收到过内容，就按 [maxRetries] 次数重连，且**每次重连都让界面看得见**
 *       （[StreamEvent.SilentRetry]）——用户看到的是"正在重连"，不是一个失败结论；
 *    ② 真到了 [hardStopMs] 才抛错，错误里说清楚"任务停在哪一步、能不能继续"。
 *
 * 已经收到过内容就绝不重试（避免把两段回答拼在一起），只做超时兜底。
 */
fun Flow<StreamEvent>.withSilenceGuard(
    retryAfterMs: Long = 60_000L,
    hardStopMs: Long = 180_000L,
    maxRetries: Int = 2,
    onRetry: (Int) -> Unit = {},
): Flow<StreamEvent> = flow {
    var attempt = 0
    // 已经产出过内容就绝不能重发：否则会把两段回答拼在一起（用户看到的是前言不搭后语）
    var produced = false
    while (true) {
        // 重发之后给更宽的时间：第一次是"是不是真没响应"，之后是"再等等看"
        val window = if (attempt == 0) retryAfterMs else hardStopMs
        try {
            emitAll(
                this@withSilenceGuard.silenceGuarded(window, hardStopMs)
                    .onEach {
                        when (it) {
                            // 2026-11-05 真机：网络断在“只出思考、还没出正式回答”阶段时，
                            // 旧逻辑把 ThinkingDelta 当成已产出，导致不再重试，用户只看到失败。
                            // 只有正式文本/工具调用才算“已经给了用户内容”；思考可以丢弃重来。
                            is StreamEvent.TextDelta -> produced = true
                            is StreamEvent.Completed -> {
                                if (it.fullText.isBlank() && it.toolCalls.isEmpty()) {
                                    throw LlmNoContentException("模型返回了空流（没有文本或工具调用）")
                                }
                                produced = true
                            }
                            else -> Unit
                        }
                    },
            )
            return@flow
        } catch (t: Throwable) {
            // 两种情况都值得重连：链路断了（Silence）、链路活着但模型没产出（NoContent）。
            // 后者如果不重连，keep-alive 会把"模型已经卡死"掩盖成永远等待。
            // 但只要吐过内容，就只能如实报错，不能重发。
            // HTTP/auth/protocol LlmException is deterministic and must never be replayed.
            // A transport IOException can be retried while no side-effecting output exists.
            val retryable = isTransientUpstreamError(t)
            if (!retryable || produced || attempt >= maxRetries) throw t
            attempt++
            onRetry(attempt)
            emit(StreamEvent.SilentRetry(attempt))
        }
    }
}

/**
 * 上游瞬时错误（只允许在"还没产出任何内容"时自动重连）：
 * - 链路抖动：IOException / 静默 / 空流；
 * - 服务端临时问题：HTTP 408 / 429（并发限制）/ 5xx。
 * 确定性错误（401/400/404 等）不重试——重发一万次也不会好，只会浪费用户 token。
 */
internal fun isTransientUpstreamError(t: Throwable): Boolean {
    if (t is LlmSilenceException || t is LlmNoContentException) return true
    // 半截流 = 上游连接被切断：还没产出内容时值得重连一次（已产出则由 withSilenceGuard 直接抛出）
    if (t is LlmStreamIncompleteException) return true
    if (t is IOException) return true
    val code = Regex("HTTP\\s+(\\d{3})").find(t.message.orEmpty())
        ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: return false
    return code == 408 || code == 429 || code in 500..599
}

/**
 * 静默看门狗（内部实现，见 [withSilenceGuard] 的语义）：
 *
 * - [livenessMs] 没有任何**字节**到达（连心跳都没有）→ 连接真的死了 → [LlmSilenceException]；
 * - [contentMs] 一直有心跳、但一个内容事件都没有 → 连接活着而模型没产出 → [LlmNoContentException]。
 *
 * 两个阈值分开是有意的：心跳证明"链路在"，但不能证明"模型还在干活"。
 */
internal fun Flow<StreamEvent>.silenceGuarded(
    livenessMs: Long,
    contentMs: Long,
): Flow<StreamEvent> = channelFlow {
    val lastByteAt = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
    val lastContentAt = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
    val watchdog = launch {
        while (isActive) {
            delay(1_000)
            val now = System.currentTimeMillis()
            if (now - lastByteAt.get() >= livenessMs) {
                throw LlmSilenceException(
                    "上游 " + (livenessMs / 1000) + " 秒没有任何数据返回（不是模型慢，是这条连接没响应）。",
                )
            }
            if (now - lastContentAt.get() >= contentMs) {
                throw LlmNoContentException(
                    "上游一直有响应、但 " + (contentMs / 1000) + " 秒没有产出任何内容（连接是活的，模型没动静）。",
                )
            }
        }
    }
    try {
        collect { event ->
            val now = System.currentTimeMillis()
            // 只要上游来了字节就续命——心跳也算（这正是修掉误杀的关键）
            lastByteAt.set(now)
            if (event !is StreamEvent.Heartbeat) lastContentAt.set(now)
            send(event)
        }
    } finally {
        watchdog.cancel()
    }
}

/** 硬超时兜底：3 分钟（够慢模型想清楚，又能兜住死连接）。 */
const val DEFAULT_IDLE_MS: Long = 180_000L

/**
 * 整体死线（审计 P1-6）：给**一整步**模型调用（含静默重连、慢速吐字节）一个总上限。
 *
 * 和 [silenceGuarded] 的区别：那个管"多久没动静"，这个管"总共允许多久"。
 * 没有整体死线时，一个每秒吐几个字节的坏连接可以让一步永远跑不完：
 * 静默重试 60s + 180s + 180s，再叠加读超时，最坏能拖到 6~7 分钟。
 *
 * 超时转成 [LlmDeadlineException]（而不是 CancellationException）：
 * 调用方要把它当"这一步失败"处理，不能当成用户点了停止。
 */
internal fun Flow<StreamEvent>.withOverallDeadline(ms: Long): Flow<StreamEvent> = flow {
    try {
        withTimeout(ms) { emitAll(this@withOverallDeadline) }
    } catch (t: TimeoutCancellationException) {
        throw LlmDeadlineException(
            "单步模型请求超过 " + (ms / 1000) + " 秒仍未完成（已尝试自动重连）。" +
                "已中止这一步，避免无限等待；可以重试或继续。",
        )
    }
}
