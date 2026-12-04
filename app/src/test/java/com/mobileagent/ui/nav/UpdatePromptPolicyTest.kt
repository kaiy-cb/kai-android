package com.mobileagent.ui.nav

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 更新弹窗时机（2026-11-04 用户要求：所有页面可提示，但正在使用/跑任务时绝不打断）。
 */
class UpdatePromptPolicyTest {

    @Test
    fun promptsOnlyWhenIdle() {
        assertTrue(UpdatePromptPolicy.shouldShow(hasUpdate = true, runningCount = 0))
        assertFalse(UpdatePromptPolicy.shouldShow(hasUpdate = true, runningCount = 1))
        assertFalse(UpdatePromptPolicy.shouldShow(hasUpdate = true, runningCount = 3))
        assertFalse(
            UpdatePromptPolicy.shouldShow(hasUpdate = true, runningCount = 0, cancelling = true),
        )
    }

    @Test
    fun noUpdateNeverPrompts() {
        assertFalse(UpdatePromptPolicy.shouldShow(hasUpdate = false, runningCount = 0))
        assertTrue(UpdatePromptPolicy.AUTO_RECHECK_INTERVAL_MS >= 60_000L)
    }
}
