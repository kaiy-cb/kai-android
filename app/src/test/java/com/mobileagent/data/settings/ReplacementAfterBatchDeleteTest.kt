package com.mobileagent.data.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 批量删除供应商时的替补选择（2026-11-12 用户要求"长按多选删除"）。
 *
 * 锁的核心缺陷：逐个删时，先删的那家可能把"马上也要被删的"选成替补，
 * 用户会看到顶部短暂切成一个已删除的供应商（幽灵卡片）。
 */
class ReplacementAfterBatchDeleteTest {

    private fun profile(id: String, baseUrl: String, verifiedAt: Long = 0L) =
        ProviderProfile(providerId = id, baseUrl = baseUrl, verifiedAt = verifiedAt)

    @Test
    fun `替补不会选中也在删除名单里的配置`() {
        val profiles = mapOf(
            "a" to profile("a", "https://a.com", 100),
            "b" to profile("b", "https://b.com", 900), // 最近验证，但也要删
            "c" to profile("c", "https://c.com", 50),
        )
        val next = ProviderProfiles.replacementAfterBatchDelete(profiles, setOf("a", "b"))
        assertEquals("c", next?.providerId)
    }

    @Test
    fun `全部删除时没有替补`() {
        val profiles = mapOf(
            "a" to profile("a", "https://a.com", 100),
            "b" to profile("b", "https://b.com", 200),
        )
        assertNull(ProviderProfiles.replacementAfterBatchDelete(profiles, setOf("a", "b")))
    }

    @Test
    fun `没有地址的幸存者不能当替补`() {
        val profiles = mapOf(
            "a" to profile("a", "https://a.com", 100),
            "empty" to profile("empty", ""),
        )
        assertNull(
            "只有名字/空档案的自定义供应商不能接手当前生效",
            ProviderProfiles.replacementAfterBatchDelete(profiles, setOf("a")),
        )
    }

    @Test
    fun `多个可用幸存者时挑最近验证的`() {
        val profiles = mapOf(
            "a" to profile("a", "https://a.com", 100),
            "old" to profile("old", "https://old.com", 10),
            "new" to profile("new", "https://new.com", 500),
        )
        assertEquals("new", ProviderProfiles.replacementAfterBatchDelete(profiles, setOf("a"))?.providerId)
    }

    @Test
    fun `空删除名单等价于普通替补选择`() {
        val profiles = mapOf(
            "a" to profile("a", "https://a.com", 100),
            "b" to profile("b", "https://b.com", 200),
        )
        assertEquals(
            ProviderProfiles.replacementAfterDelete(profiles, "a")?.providerId,
            ProviderProfiles.replacementAfterBatchDelete(profiles, setOf("a"))?.providerId,
        )
    }
}
