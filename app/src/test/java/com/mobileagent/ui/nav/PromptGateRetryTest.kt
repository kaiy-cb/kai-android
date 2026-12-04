package com.mobileagent.ui.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 登录后首屏门禁的自动重试节奏（用户反馈：注册登录后直接出现"加载失败"，点重试才正常）。
 * 2026-11-03 起：首次失败后按 1s / 2s / 4s / 6s / 8s 退避，共 6 次尝试（约 21s），
 * 给“刚登录时设备注册 + attestation”足够时间；仍失败才提示用户。
 */
class PromptGateRetryTest {

    @Test
    fun `retry delays grow then stop`() {
        assertEquals(1_000L, PromptGateRetry.delayAfterFailedAttempts(0))
        assertEquals(2_000L, PromptGateRetry.delayAfterFailedAttempts(1))
        assertEquals(4_000L, PromptGateRetry.delayAfterFailedAttempts(2))
        assertEquals(6_000L, PromptGateRetry.delayAfterFailedAttempts(3))
        assertEquals(8_000L, PromptGateRetry.delayAfterFailedAttempts(4))
        assertNull(PromptGateRetry.delayAfterFailedAttempts(5))
        assertNull(PromptGateRetry.delayAfterFailedAttempts(99))
    }

    @Test
    fun `attempts are bounded and total wait stays short`() {
        assertEquals(6, PromptGateRetry.totalAttempts)
        var waited = 0L
        var failed = 0
        while (true) {
            val d = PromptGateRetry.delayAfterFailedAttempts(failed) ?: break
            waited += d
            failed++
        }
        assertEquals(21_000L, waited)
        assertEquals(5, failed)
    }
}
