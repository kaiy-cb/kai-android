package com.mobileagent.data.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * pro 内容包同步节奏（契约 §2.4）：6h TTL、版本前进、403 后 1 小时冷却。
 *
 * 这段逻辑写错就是两种事故：全员每 60 秒被 403 打一次（风暴），
 * 或会员永远拿不到 pro 内容（TTL/版本的判定写反）。
 */
class AgentPackProRulesTest {

    private val now = 1_760_000_000_000L

    @Test
    fun `fetches when no cache`() {
        assertTrue(AgentPackProRules.shouldFetch(hasCache = false, fetchedAtMs = 0L, blockedUntilMs = 0L, now = now))
    }

    @Test
    fun `does not refetch within ttl`() {
        assertFalse(
            AgentPackProRules.shouldFetch(
                hasCache = true,
                fetchedAtMs = now - 60_000L,
                blockedUntilMs = 0L,
                now = now,
            ),
        )
    }

    @Test
    fun `refetches after ttl`() {
        assertTrue(
            AgentPackProRules.shouldFetch(
                hasCache = true,
                fetchedAtMs = now - AgentPackProRules.TTL_MS - 1L,
                blockedUntilMs = 0L,
                now = now,
            ),
        )
    }

    @Test
    fun `respects forbidden cooldown`() {
        assertFalse(
            AgentPackProRules.shouldFetch(
                hasCache = false,
                fetchedAtMs = 0L,
                blockedUntilMs = now + 30 * 60_000L,
                now = now,
            ),
        )
        assertTrue(
            "冷却结束后即使无缓存也要能重试",
            AgentPackProRules.shouldFetch(
                hasCache = false,
                fetchedAtMs = 0L,
                blockedUntilMs = now - 1L,
                now = now,
            ),
        )
        assertEquals(now + AgentPackProRules.FORBIDDEN_COOLDOWN_MS, AgentPackProRules.cooldownUntil(now))
        assertEquals(60 * 60 * 1000L, AgentPackProRules.FORBIDDEN_COOLDOWN_MS)
    }

    @Test
    fun `version must move forward to replace cache`() {
        assertTrue(AgentPackProRules.isNewerVersion(incoming = 3, cached = 2))
        assertFalse(AgentPackProRules.isNewerVersion(incoming = 2, cached = 2))
        assertFalse(AgentPackProRules.isNewerVersion(incoming = 1, cached = 2))
    }
}
