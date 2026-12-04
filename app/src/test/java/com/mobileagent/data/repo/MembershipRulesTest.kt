package com.mobileagent.data.repo

import com.mobileagent.data.remote.KaiAccountClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会员判定语义（契约 §2.2）：过期 / 非会员 / 快照不新鲜都必须判"不可用"，
 * 因为"离线继续用会员"正是破解者最想要的行为。
 */
class MembershipRulesTest {

    private val now = 1_760_000_000_000L

    private fun info(
        plan: String = "pro",
        expires: String = "2026-11-27 12:00:00.000Z",
        isMember: Boolean = true,
    ) = KaiAccountClient.MembershipInfo(
        plan = plan,
        planExpires = expires,
        isMember = isMember,
        daysLeft = 30,
        cardUrl = "",
        priceNote = "",
        benefits = emptyList(),
        redeemEnabled = true,
        contact = "",
    )

    @Test
    fun `parses pocketbase and iso expiry formats`() {
        val pb = MembershipRules.parseExpiryMs("2026-10-28 12:00:00.000Z")
        val iso = MembershipRules.parseExpiryMs("2026-10-28T12:00:00.000Z")
        assertEquals(iso, pb)
        assertTrue(pb != null && pb > 0L)
        assertNull(MembershipRules.parseExpiryMs(null))
        assertNull(MembershipRules.parseExpiryMs(""))
        assertNull(MembershipRules.parseExpiryMs("不是时间"))
    }

    @Test
    fun `freshness rejects never fetched and expired snapshot`() {
        assertFalse(MembershipRules.isFresh(0L, now))
        assertTrue(MembershipRules.isFresh(now - 1_000L, now))
        assertFalse("刚好超过 TTL 即失效", MembershipRules.isFresh(now - MembershipRules.MEMBERSHIP_TTL_MS, now))
        assertFalse("未来时间戳（时钟异常）也不放行", MembershipRules.isFresh(now + 60_000L, now))
    }

    @Test
    fun `member usable requires token fresh member and future expiry`() {
        val future = "2027-01-01 00:00:00.000Z"
        assertTrue(MembershipRules.isUsable(info(expires = future), true, now - 1_000L, now))
        assertFalse("没登录", MembershipRules.isUsable(info(expires = future), false, now - 1_000L, now))
        assertFalse("非会员", MembershipRules.isUsable(info(expires = future, isMember = false), true, now - 1_000L, now))
        assertFalse("快照过期", MembershipRules.isUsable(info(expires = future), true, now - 10 * 60_000L, now))
        assertFalse(
            "会员已到期",
            MembershipRules.isUsable(info(expires = "2020-01-01 00:00:00.000Z"), true, now - 1_000L, now),
        )
        assertFalse(
            "到期时间解析不到 → 不放行",
            MembershipRules.isUsable(info(expires = ""), true, now - 1_000L, now),
        )
        assertFalse("没有快照", MembershipRules.isUsable(null, true, now - 1_000L, now))
    }

    @Test
    fun `snapshot ttl keeps a usable window even for tiny server ttl`() {
        // 服务端 ttl=30s 时旧算式 (30*1000-30000)=0 → isFresh 永远 false（专家档永久锁）。
        assertEquals(25_000L, MembershipRules.effectiveSnapshotTtlMs(30))
        // 常规 300s：余量上限 30s → 270s（保证不会因为余量把新鲜期吃掉太多）
        assertEquals(270_000L, MembershipRules.effectiveSnapshotTtlMs(300))
        // 异常小/异常大都收敛到 [30,900] 秒区间，且新鲜期永远 > 0
        assertTrue(MembershipRules.effectiveSnapshotTtlMs(1) >= 25_000L)
        assertTrue(MembershipRules.effectiveSnapshotTtlMs(3600) >= 5_000L)
        assertTrue("新鲜期必须为正，否则付费功能会永久锁死", MembershipRules.effectiveSnapshotTtlMs(30) > 0)
    }

    @Test
    fun `expert mode requires both entitlement feature and usable membership`() {
        assertTrue(MembershipRules.canUseExpertMode(expertFeatureOk = true, memberUsable = true))
        assertFalse(MembershipRules.canUseExpertMode(expertFeatureOk = false, memberUsable = true))
        assertFalse(MembershipRules.canUseExpertMode(expertFeatureOk = true, memberUsable = false))
        assertFalse(MembershipRules.canUseExpertMode(expertFeatureOk = false, memberUsable = false))
    }
}
