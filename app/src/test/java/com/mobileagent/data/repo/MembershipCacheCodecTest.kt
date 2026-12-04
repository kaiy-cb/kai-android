package com.mobileagent.data.repo

import com.mobileagent.data.remote.KaiAccountClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会员状态本地缓存（2026-11-04：冷启动快速新建话题时会员未解锁的竞态修复）。
 */
class MembershipCacheCodecTest {

    private val now = 1_800_000_000_000L
    private val future = "2028-12-31T00:00:00Z"

    private fun info(
        isMember: Boolean = true,
        planExpires: String = future,
        freeMode: Boolean = false,
        freeModeExpires: String = "",
    ) = KaiAccountClient.MembershipInfo(
        plan = if (freeMode) "free" else "pro",
        planExpires = planExpires,
        isMember = isMember,
        daysLeft = 30,
        cardUrl = "https://example.com/card",
        priceNote = "¥",
        benefits = listOf("专家档", "子代理"),
        redeemEnabled = true,
        contact = "客服",
        freeMode = freeMode,
        freeModeLabel = "免费模式",
        freeModeMode = "all",
        freeModeExpires = freeModeExpires,
        freeModeNote = "测试",
    )

    @Test
    fun roundTripKeepsMemberAndBenefitFields() {
        val cached = MembershipCacheCodec.decode(
            MembershipCacheCodec.encode(info(), now),
            now,
        )
        assertNotNull(cached)
        val (m, at) = cached!!
        assertEquals(now, at)
        assertTrue(m.isMember)
        assertEquals("pro", m.plan)
        assertEquals(listOf("专家档", "子代理"), m.benefits)
        assertEquals("免费模式", m.freeModeLabel)
    }

    @Test
    fun expiredPlanOrFreeModeLosesMemberFlagButStaysReadable() {
        val past = "2020-01-01T00:00:00Z"
        val paid = MembershipCacheCodec.decode(
            MembershipCacheCodec.encode(info(planExpires = past), now), now,
        )!!
        assertFalse(paid.first.isMember)

        val free = MembershipCacheCodec.decode(
            MembershipCacheCodec.encode(info(freeMode = true, freeModeExpires = past), now), now,
        )!!
        assertFalse(free.first.isMember)
        assertFalse(free.first.freeMode)
    }

    @Test
    fun staleOrBrokenCacheIsIgnored() {
        assertNull(MembershipCacheCodec.decode(null, now))
        assertNull(MembershipCacheCodec.decode("junk", now))
        val old = now - MembershipCacheCodec.MAX_AGE_MS - 1
        assertNull(MembershipCacheCodec.decode(MembershipCacheCodec.encode(info(), old), now))
        // 时钟回拨（缓存时间在未来太多）也当坏数据
        assertNull(MembershipCacheCodec.decode(MembershipCacheCodec.encode(info(), now + 3_600_000L), now))
    }
}
