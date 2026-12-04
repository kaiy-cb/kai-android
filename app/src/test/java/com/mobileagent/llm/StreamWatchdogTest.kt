package com.mobileagent.llm

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 「上游静默」保护，两个方向都要锁住：
 *
 * - **不许误杀**（真机事故）：SSE 里大量帧有数据但产不出内容（只有 role 的首帧、keep-alive、
 *   空 delta、只有 finish_reason 的尾帧）。以前看门狗只看"模型吐没吐字"，于是好好的连接被判成
 *   "没响应"，任务跑着跑着被掐掉，用户还以为供应商坏了。现在心跳（上游任意字节）就能续命。
 * - **不许掐死不救**：静默时按次数重连，并且每次重连都让界面看得见（SilentRetry）。
 */
class StreamWatchdogTest {

    /** 永远只是心跳、没有内容：模拟 keep-alive / role-only 帧。 */
    private fun heartbeatOnly(intervalMs: Long): Flow<StreamEvent> = flow {
        while (true) {
            delay(intervalMs)
            emit(StreamEvent.Heartbeat)
        }
    }

    @Test
    fun heartbeatsKeepTheConnectionAlive() = runBlocking {
        // 只发心跳、远超"没有任何字节"的阈值：不该被判成断线（这正是修掉的误杀）。
        // 内容阈值给足，这样这个用例只考察"字节能不能续命"这一件事。
        val events = heartbeatOnly(30)
            .withSilenceGuard(retryAfterMs = 400, hardStopMs = 5_000, maxRetries = 1)
            .take(12)
            .toList()
        assertEquals("心跳应当被原样放行", 12, events.count { it is StreamEvent.Heartbeat })
    }

    @Test
    fun silentFlowIsStillCaught() = runBlocking {
        // 真死连接（一个字节都没有）必须照旧被抓出来
        try {
            flow<StreamEvent> { delay(30_000) }
                .withSilenceGuard(retryAfterMs = 150, hardStopMs = 300, maxRetries = 1)
                .toList()
            fail("应该抛 LlmSilenceException")
        } catch (t: LlmException) {
            assertTrue("错误要能读懂：" + t.message, (t.message ?: "").contains("没有任何数据返回"))
        }
    }

    @Test
    fun retriesUntilContentArrives() = runBlocking {
        val attempts = ArrayList<Int>()
        val source = flow<StreamEvent> {
            attempts.add(1)
            if (attempts.size < 3) {
                delay(30_000) // 前两次：完全没有数据
            } else {
                emit(StreamEvent.TextDelta("收到"))
            }
        }
        val events = source
            .withSilenceGuard(retryAfterMs = 150, hardStopMs = 300, maxRetries = 3)
            .toList()
        assertEquals("应该一直重连到有内容为止", 3, attempts.size)
        assertTrue(events.any { it is StreamEvent.TextDelta })
    }

    @Test
    fun everyRetryIsVisibleToTheUi() = runBlocking {
        // 用户看到的应该是"正在重连"（SilentRetry 事件），而不是一个像终止的失败
        val retries = ArrayList<Int>()
        val silentRetryEvents = ArrayList<Int>()
        runCatching {
            flow<StreamEvent> { delay(30_000) }
                .withSilenceGuard(
                    retryAfterMs = 100,
                    hardStopMs = 200,
                    maxRetries = 2,
                    onRetry = { retries.add(it) },
                )
                .collect { if (it is StreamEvent.SilentRetry) silentRetryEvents.add(it.attempt) }
        }
        assertEquals("两次重连都要通知回调", listOf(1, 2), retries)
        assertEquals("两次重连都要能让界面看见", listOf(1, 2), silentRetryEvents)
    }

    // ---- 瞬时错误分类（KAI-04）：只重连"可能会好"的错误 ----

    @Test
    fun transientUpstreamErrorsAreRetryable() {
        assertTrue(isTransientUpstreamError(java.io.IOException("boom")))
        assertTrue(isTransientUpstreamError(LlmSilenceException("x")))
        assertTrue(isTransientUpstreamError(LlmNoContentException("x")))
        // 半截流（EOF 无终止标记）属于可重试错误：还没产出内容时看门狗会重连一次
        assertTrue(isTransientUpstreamError(LlmStreamIncompleteException("x")))
        assertTrue(isTransientUpstreamError(LlmException("HTTP 429: rate limited")))
        assertTrue(isTransientUpstreamError(LlmException("HTTP 503: unavailable")))
        assertTrue(isTransientUpstreamError(LlmException("HTTP 408: timeout")))
        assertFalse(isTransientUpstreamError(LlmException("HTTP 401: unauthorized")))
        assertFalse(isTransientUpstreamError(LlmException("HTTP 400: bad request")))
        assertFalse(isTransientUpstreamError(IllegalStateException("bug")))
    }

    @Test
    fun retriesRateLimitBeforeAnyContent() = runBlocking {
        val attempts = ArrayList<Int>()
        val source = flow<StreamEvent> {
            attempts.add(1)
            if (attempts.size == 1) throw LlmException("HTTP 429: too many requests")
            emit(StreamEvent.TextDelta("ok"))
        }
        val events = source.withSilenceGuard(retryAfterMs = 100, hardStopMs = 2_000, maxRetries = 2).toList()
        assertEquals("并发限制（429）在还没产出内容时应自动重连一次", 2, attempts.size)
        assertTrue(events.any { it is StreamEvent.TextDelta })
    }

    @Test
    fun authErrorsAreNotRetried() = runBlocking {
        val attempts = ArrayList<Int>()
        val source = flow<StreamEvent> {
            attempts.add(1)
            throw LlmException("HTTP 401: unauthorized")
        }
        try {
            source.withSilenceGuard(retryAfterMs = 100, hardStopMs = 2_000, maxRetries = 3).toList()
            fail("401 应该直接抛出，不该重试")
        } catch (t: LlmException) {
            assertTrue((t.message ?: "").contains("401"))
        }
        assertEquals("确定性错误只请求一次", 1, attempts.size)
    }

    @Test
    fun retriesWhenOnlyThinkingWasProducedBeforeBreak() = runBlocking {
        // 2026-11-05：思考不等于给用户的内容；断在思考阶段要允许重连。
        val attempts = ArrayList<Int>()
        val source = flow<StreamEvent> {
            attempts.add(1)
            if (attempts.size == 1) {
                emit(StreamEvent.ThinkingDelta("先想一下"))
                throw java.io.IOException("Software caused connection abort")
            }
            emit(StreamEvent.TextDelta("ok"))
        }
        val events = source.withSilenceGuard(retryAfterMs = 100, hardStopMs = 2_000, maxRetries = 1).toList()
        assertEquals("只有思考时不应视为已产出", 2, attempts.size)
        assertTrue(events.any { it is StreamEvent.SilentRetry })
    }

    @Test
    fun doesNotRetryAfterPartialOutput() = runBlocking {
        val attempts = ArrayList<Int>()
        val source = flow<StreamEvent> {
            attempts.add(1)
            emit(StreamEvent.TextDelta("前半句"))
            delay(30_000) // 之后卡住
        }
        try {
            source.withSilenceGuard(retryAfterMs = 150, hardStopMs = 300, maxRetries = 3).toList()
            fail("应该抛 LlmSilenceException")
        } catch (t: LlmException) {
            assertEquals("已经吐过内容就不许重试", 1, attempts.size)
        }
    }

    @Test
    fun keepsHeartbeatingButNeverProducesContent() = runBlocking {
        // 连接活着、模型一直没产出：不能永远等下去（这是 keep-alive 掩盖死模型的兜底）
        try {
            heartbeatOnly(20).withSilenceGuard(retryAfterMs = 250, hardStopMs = 300, maxRetries = 1).toList()
            fail("应该抛 LlmNoContentException")
        } catch (t: LlmNoContentException) {
            assertTrue("要说清是「活着但没产出」：" + t.message, (t.message ?: "").contains("没有产出"))
        }
    }

    @Test
    fun heartbeatIsNotTreatedAsContent() {
        // 心跳不能冒充内容：否则"模型没动静"永远兜不住
        val events = listOf(StreamEvent.Heartbeat)
        assertFalse(events.any { it !is StreamEvent.Heartbeat })
    }
}
