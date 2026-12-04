package com.mobileagent.ui.membership

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会员状态 UI 的"冷启动不闪锁"规则（2026-11-04 用户反馈）。
 *
 * - 还没拿到服务端状态（known=false）→ **先乐观解锁**，不显示 🔒；
 * - 已知是会员 → 解锁；
 * - 已知不是会员 → 锁（真正的付费门禁在服务端）。
 */
class MembershipUiStateTest {

    private fun view(isMember: Boolean) = MembershipView(
        plan = if (isMember) "pro" else "free",
        planExpires = "2028-01-01T00:00:00Z",
        isMember = isMember,
        daysLeft = 30,
        cardUrl = "",
        priceNote = "",
        benefits = emptyList(),
        redeemEnabled = true,
        contact = "",
    )

    @Test
    fun unknownStateIsOptimisticallyUnlocked() {
        val state = MembershipUiState()
        assertFalse(state.known)
        assertTrue("还没拉到会员状态时不应显示锁", state.expertUnlocked)
    }

    @Test
    fun knownMemberIsUnlockedAndKnownNonMemberIsLocked() {
        assertTrue(MembershipUiState(info = view(true)).expertUnlocked)
        assertFalse(MembershipUiState(info = view(false)).expertUnlocked)
    }
}
