package com.mobileagent.llm

import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 多 Key / 多渠道自动切换策略的纯逻辑测试（不碰真实 Key、不发网络请求）。
 *
 * 覆盖：顺序选择、渠道展开后的路线切换、429 冷却（含跨任务）、
 * 错误分类（该切/不该切）、流式中断后重试的"重新开始"语义。
 */
class KeyFailoverTest {

    private fun http(code: Int): Throwable = LlmException("HTTP $code: boom", httpStatus = code)

    @Before
    fun resetCooldowns() {
        // KeyCooldownStore 是进程级对象：每个用例都从干净状态开始，避免假时钟互相污染
        KeyCooldownStore.clearForTest()
    }

    private fun session(vararg slots: String, clock: () -> Long = { 0L }): KeyFailoverSession =
        KeyFailoverSession(slots.toList(), clock)

    // ---------- 错误分类 ----------

    @Test
    fun switchableStatuses_shouldSwitch() {
        listOf(401, 402, 403, 408, 429, 500, 502, 503, 504).forEach { code ->
            assertTrue("HTTP $code 应触发切换", KeyFailoverPolicy.shouldSwitch(http(code)))
        }
    }

    @Test
    fun parameterAndContextErrors_shouldNotSwitch() {
        assertFalse("400 是请求本身的问题", KeyFailoverPolicy.shouldSwitch(http(400)))
        assertFalse("422 语义错误不该切", KeyFailoverPolicy.shouldSwitch(http(422)))
    }

    @Test
    fun timeoutsAndNetworkErrors_shouldSwitch_butCancellationShouldNot() {
        assertTrue(KeyFailoverPolicy.shouldSwitch(SocketTimeoutException("read timed out")))
        assertTrue(KeyFailoverPolicy.shouldSwitch(IOException("connection reset")))
        assertTrue(KeyFailoverPolicy.shouldSwitch(LlmSilenceException("上游静默")))
        assertTrue(KeyFailoverPolicy.shouldSwitch(LlmNoContentException("空流")))
        assertTrue(KeyFailoverPolicy.shouldSwitch(LlmDeadlineException("单步超时")))
        assertFalse(KeyFailoverPolicy.shouldSwitch(CancellationException("用户点了停止")))
    }

    @Test
    fun legacyExceptionMessage_statusIsParsedAsFallback() {
        // 旧客户端没传 httpStatus 时也要能分类（兼容已发布版本）
        assertTrue(KeyFailoverPolicy.shouldSwitch(LlmException("HTTP 401: Unauthorized")))
        assertTrue(KeyFailoverPolicy.shouldSwitch(LlmException("HTTP 503: unavailable")))
        assertFalse(KeyFailoverPolicy.shouldSwitch(LlmException("HTTP 400: bad request")))
    }

    // ---------- 顺序选择 / 粘住 ----------

    @Test
    fun noFailure_keepsUsingFirstRoute_sticky() {
        val s = session("a#0", "b#0", "c#0")
        assertEquals(0, s.currentIndex)
        assertEquals(0, s.switchCount)
    }

    @Test
    fun failures_moveForwardInOrder_thenGiveUp() {
        val s = session("a#0", "b#0", "c#0")
        assertEquals(1, s.onFailure(http(401)))
        assertEquals(1, s.currentIndex)
        assertEquals(2, s.onFailure(http(500)))
        assertEquals(2, s.currentIndex)
        // 三条都试过：不再原地打转
        assertNull(s.onFailure(http(500)))
        assertEquals(2, s.switchCount)
    }

    @Test
    fun nonSwitchableError_doesNotAdvance() {
        val s = session("a#0", "b#0", "c#0")
        assertNull(s.onFailure(http(400)))
        assertEquals(0, s.currentIndex)
        assertEquals(0, s.switchCount)
    }

    // ---------- 429 冷却 ----------

    @Test
    fun rateLimitedRoute_isSkippedDuringCooldown() {
        var now = 1_000L
        val s = session("p#0", "p#1", clock = { now })
        // 路线0 被 429 → 换到路线1，路线0 进 60s 冷却
        assertEquals(1, s.onFailure(http(429)))
        assertTrue(s.inCooldown(0))
        // 60s 内路线1 也失败（5xx）：路线0 还在冷却，且是唯一剩下的 → 不能切
        assertNull(s.onFailure(http(500)))
        now += KeyFailoverPolicy.COOLDOWN_429_MS + 1
        assertFalse(s.inCooldown(0))
    }

    @Test
    fun rateLimitOnlyAffectsTheFailingRoute() {
        var now = 500L
        val s = session("p#0", "p#1", "p#2", clock = { now })
        assertEquals(1, s.onFailure(http(429)))
        assertTrue(s.inCooldown(0))
        assertFalse(s.inCooldown(1))
        assertEquals(2, s.onFailure(http(502)))
        assertFalse(s.inCooldown(1))
    }

    // ---------- 流式中断：丢弃半截、整轮重来 ----------

    @Test
    fun afterSwitch_retryStartsFromNewRoute_notFromPartialAttempt() {
        val s = session("p#0", "p#1")
        val next = s.onFailure(http(429))
        assertEquals("应换到备用路线", 1, next)
        // 调用方会用 routes[next] 重新发整轮；session 只记"当前路线/已试过"，
        // 没有任何"半截输出"状态可被带进下一次请求（输出缓冲在 AgentLoop 每轮开头清空）。
        assertEquals(1, s.currentIndex)
        assertNull(s.onFailure(http(429)))
    }

    // ---------- 429 冷却跨任务（进程级记忆） ----------

    @Test
    fun rateLimitCooldown_survivesAcrossRuns_untilItExpires() {
        KeyCooldownStore.clearForTest()
        val slot = "test-provider-429#0"
        KeyCooldownStore.mark(slot, now = 1_000L)
        assertTrue(KeyCooldownStore.remainingMs(slot, now = 2_000L) > 0L)
        assertEquals(
            0L,
            KeyCooldownStore.remainingMs(
                slot,
                now = 1_000L + KeyFailoverPolicy.COOLDOWN_429_MS + 1,
            ),
        )
        val fresh = session(slot, "test-provider-429#1", clock = { 2_000L })
        assertTrue(fresh.inCooldown(0))
        KeyCooldownStore.clearForTest()
    }
}
