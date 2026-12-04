package com.mobileagent.data.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 云端内容下载失败退避（审计 P1-7/P1-18）：
 * 以前失败后每个心跳（60 秒）都重试，传错包会变成全量设备的重试风暴。
 */
class ContentSyncBackoffTest {

    @Test
    fun `delay grows exponentially and caps at one hour`() {
        assertEquals(60_000L, ContentSyncBackoff.delayMs(1))
        assertEquals(120_000L, ContentSyncBackoff.delayMs(2))
        assertEquals(240_000L, ContentSyncBackoff.delayMs(3))
        assertEquals(3_600_000L, ContentSyncBackoff.delayMs(20))
        assertEquals(0L, ContentSyncBackoff.delayMs(0))
    }

    @Test
    fun `first failure blocks retry for one minute`() {
        val now = 1_000_000L
        assertFalse(ContentSyncBackoff.shouldAttempt(lastFailureAt = now, failures = 1, now = now + 59_000))
        assertTrue(ContentSyncBackoff.shouldAttempt(lastFailureAt = now, failures = 1, now = now + 60_000))
    }

    @Test
    fun `no failures means always allowed`() {
        assertTrue(ContentSyncBackoff.shouldAttempt(lastFailureAt = 1L, failures = 0, now = 2L))
        assertTrue(ContentSyncBackoff.shouldAttempt(lastFailureAt = 0L, failures = 3, now = 2L))
    }

    @Test
    fun `higher failure count waits longer`() {
        val now = 10_000_000L
        val last = now - 300_000L // 5 分钟前失败
        // 第二次失败后只需等 2 分钟 → 已可重试
        assertTrue(ContentSyncBackoff.shouldAttempt(last, failures = 2, now = now))
        // 第五次失败后要等 16 分钟 → 还不能重试
        assertFalse(ContentSyncBackoff.shouldAttempt(last, failures = 5, now = now))
    }
}
