package com.mobileagent.data.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubagentRetryTest {

    @Test
    fun `transient server errors are retryable`() {
        listOf(
            "服务器忙（HTTP 502），稍后再试",
            "服务端许可失败：HTTP 503",
            "HTTP 504 gateway timeout",
            "failed to connect to api.example.com",
            "unexpected end of stream",
        ).forEach { msg ->
            assertTrue(msg, SubagentRetry.isTransientMessage(msg))
        }
    }

    @Test
    fun `business errors are not retried`() {
        listOf(
            "这是会员能力：服务端未授权（feature_required）",
            "需要登录后使用会员能力",
            "base_url must be https",
            "",
        ).forEach { msg ->
            assertFalse(msg, SubagentRetry.isTransientMessage(msg))
        }
    }

    @Test
    fun `backoff grows with attempts and is bounded`() {
        assertEquals(700L, SubagentRetry.backoffMs(0))
        assertEquals(1_600L, SubagentRetry.backoffMs(1))
        assertEquals(2_600L, SubagentRetry.backoffMs(2))
        assertEquals(2_600L, SubagentRetry.backoffMs(9))
    }

    @Test
    fun `cooldown remaining never goes negative`() {
        val now = 1_000_000L
        assertEquals(SubagentRetry.COOLDOWN_MS, SubagentRetry.cooldownRemainingMs(now + SubagentRetry.COOLDOWN_MS, now))
        assertEquals(0L, SubagentRetry.cooldownRemainingMs(now - 1, now))
    }

    @Test
    fun `max attempts is three`() {
        assertEquals(3, SubagentRetry.MAX_ATTEMPTS)
    }

    @Test
    fun `busy cooldown message tells model to do the work itself`() {
        val busy = IllegalStateException("subagent_busy_cooldown")
        assertTrue(RunGuard.shouldFallbackToSelf(busy))
        val friendly = RunGuard.friendly(busy)
        assertTrue(friendly.contains("暂时繁忙"))
        assertTrue(friendly.contains("直接"))
        assertTrue(RunGuard.shouldFallbackToSelf(IllegalStateException("HTTP 502")))
        assertFalse(RunGuard.shouldFallbackToSelf(IllegalStateException("feature_required")))
    }
}
