package com.mobileagent.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「云端环境」页的会员门禁（纯逻辑，JVM 可单测）。
 *
 * 回归目标（2026-11-10 真机 bug）：未开通会员的账号也能打开云端环境开关；
 * 这里锁死"非会员只能关不能开"，并锁定锁卡文案，避免以后回退。
 */
class CloudEnvMembershipUiTest {

    @Test
    fun `non member can never enable`() {
        assertFalse(
            "非会员不能打开云端环境开关",
            CloudEnvMembershipUi.canToggle(entitled = false, wantEnabled = true),
        )
        assertTrue(
            "非会员要能关闭历史遗留的开关（会员到期后清理旧状态）",
            CloudEnvMembershipUi.canToggle(entitled = false, wantEnabled = false),
        )
    }

    @Test
    fun `member can toggle both ways`() {
        assertTrue(CloudEnvMembershipUi.canToggle(entitled = true, wantEnabled = true))
        assertTrue(CloudEnvMembershipUi.canToggle(entitled = true, wantEnabled = false))
    }

    @Test
    fun `lock copy tells user it is a member feature and data is safe`() {
        assertEquals("云端环境是会员功能", CloudEnvMembershipUi.LOCK_TITLE)
        assertTrue("要说明未开通时不会调用云端", CloudEnvMembershipUi.LOCK_DESC.contains("不会调用云端"))
        assertTrue("提示要能引导开通", CloudEnvMembershipUi.LOCK_HINT.contains("开通会员"))
        assertEquals("去开通", CloudEnvMembershipUi.OPEN_MEMBERSHIP)
    }
}
