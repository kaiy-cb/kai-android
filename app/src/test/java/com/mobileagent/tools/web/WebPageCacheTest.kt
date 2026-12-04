package com.mobileagent.tools.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 同一对话网页缓存（2026-11-04 用户要求：避免重复抓）。 */
class WebPageCacheTest {

    private var now = 1_800_000_000_000L
    private fun cache(maxPerConv: Int = 12, maxConv: Int = 20) = WebPageCache(
        ttlMs = 10 * 60 * 1000L,
        maxPerConversation = maxPerConv,
        maxConversations = maxConv,
        now = { now },
    )

    @Test
    fun cachesPerConversationOnly() {
        val c = cache()
        c.put(1L, "https://example.com/a", "body-a")
        assertEquals("body-a", c.get(1L, "https://example.com/a")?.body)
        assertNull("不同对话不能串用", c.get(2L, "https://example.com/a"))
    }

    @Test
    fun urlNormalizationIgnoresFragmentAndTrailingSlash() {
        val c = cache()
        c.put(1L, "https://example.com/a/#section", "body")
        assertEquals("body", c.get(1L, "https://example.com/a")?.body)
        assertEquals("body", c.get(1L, "https://example.com/a/#other")?.body)
    }

    @Test
    fun expiresAfterTtl() {
        val c = cache()
        c.put(1L, "https://example.com/a", "body")
        now += 10 * 60 * 1000L + 1
        assertNull(c.get(1L, "https://example.com/a"))
    }

    @Test
    fun evictsOldestWithinConversationLimit() {
        val c = cache(maxPerConv = 2)
        c.put(1L, "https://example.com/1", "1")
        c.put(1L, "https://example.com/2", "2")
        c.put(1L, "https://example.com/3", "3")
        assertNull(c.get(1L, "https://example.com/1"))
        assertEquals("3", c.get(1L, "https://example.com/3")?.body)
    }
}
