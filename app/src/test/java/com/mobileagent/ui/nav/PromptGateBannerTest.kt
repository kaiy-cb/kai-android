package com.mobileagent.ui.nav

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-11-15 审计 P0-2.3：云端内容未就绪时只能给聊天页一条轻提示，不能全屏锁死 App。
 */
class PromptGateBannerTest {

    @Test
    fun `banner shows while content is not ready`() {
        assertTrue(showPromptGateBanner(ready = false, dismissed = false))
    }

    @Test
    fun `banner hides once content is ready`() {
        assertFalse(showPromptGateBanner(ready = true, dismissed = false))
    }

    @Test
    fun `banner hides when user dismissed it`() {
        assertFalse(showPromptGateBanner(ready = false, dismissed = true))
    }

    @Test
    fun `ready and dismissed hide together`() {
        assertFalse(showPromptGateBanner(ready = true, dismissed = true))
    }
}
