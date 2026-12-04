package com.mobileagent.agent

import com.mobileagent.llm.LlmException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「上下文超限」的识别。
 *
 * 识别准了才有意义：认出来 → 压缩后重试（任务继续）；认不出来 → 任务直接失败。
 * 但也不能乱认：把网络错误当成超限，会白白压缩一遍上下文（丢历史还多花一次模型调用）。
 */
class ContextOverflowDetectTest {

    @Test
    fun recognizesProviderWording() {
        // 各家措辞都不一样，真机上都被包成 "HTTP 400: ..." 的形式
        val messages = listOf(
            "HTTP 400: This model's maximum context length is 128000 tokens",
            "HTTP 400: context_length_exceeded",
            "HTTP 400: prompt is too long: 210000 tokens > 200000 maximum",
            "HTTP 400: input is too long for requested model",
            "HTTP 400: too many tokens, please reduce the length of the messages",
            "HTTP 400: 上下文长度超出限制",
            "HTTP 400: request exceeds the maximum context window",
        )
        messages.forEach { text ->
            assertTrue("应该认出来：$text", AgentLoop.isContextOverflow(LlmException(text)))
        }
    }

    @Test
    fun doesNotSwallowOtherErrors() {
        val others = listOf(
            "HTTP 401: invalid api key",
            "HTTP 429: rate limit exceeded",
            "HTTP 500: internal server error",
            "连接被拒绝：Connection refused",
            "读取超时",
            "",
        )
        others.forEach { text ->
            assertFalse("不该认成超限：$text", AgentLoop.isContextOverflow(LlmException(text)))
        }
    }

    @Test
    fun handlesNullMessage() {
        assertFalse(AgentLoop.isContextOverflow(RuntimeException()))
    }

    @Test
    fun recognizesToolPairing400() {
        // 2026-10-31 真机 49 步任务末尾真实出现过这条，导致整轮失败
        val real = "HTTP 400: An assistant message with 'tool_calls' must be followed by tool messages " +
            "responding to each 'tool_call_id'. (insufficient tool messages following tool_calls message)"
        assertTrue(AgentLoop.isToolPairingError(LlmException(real)))
    }

    @Test
    fun doesNotTreatOther400AsPairingError() {
        assertFalse(AgentLoop.isToolPairingError(LlmException("HTTP 400: context_length_exceeded")))
        assertFalse(AgentLoop.isToolPairingError(LlmException("HTTP 400: invalid model")))
        assertFalse(AgentLoop.isToolPairingError(RuntimeException()))
        assertFalse(AgentLoop.isToolPairingError(LlmException("HTTP 429: rate limit")))
    }

    @Test
    fun doesNotTreatOther400AsOverflow() {
        // 2026-11-09 真机：任务卡在低占用却反复“自动压缩”，根因之一是把 400 里
        // max_tokens/图片过大等泛化 "exceeds the maximum" 误判成上下文超限。
        listOf(
            "HTTP 400: max_tokens is too large: 393216 > 8192",
            "HTTP 400: image exceeds the maximum allowed size",
            "HTTP 400: invalid max_tokens value",
            "HTTP 400: tool parameters exceed the maximum allowed size",
        ).forEach { text ->
            assertFalse("不该认成上下文超限：$text", AgentLoop.isContextOverflow(LlmException(text)))
        }
    }
}
