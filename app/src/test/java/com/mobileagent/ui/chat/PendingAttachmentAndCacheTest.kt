package com.mobileagent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

/**
 * Wave2-C R3 修复的纯逻辑单测：
 * - 待发送附件「只把落盘路径放进 Bundle」的序列化/恢复筛选（审计 P1-2）；
 * - 图片解码 LRU 的容量与淘汰顺序（审计 P1-4）。
 */
class PendingAttachmentAndCacheTest {

    // ---------------------------------------------------------------- 附件落盘路径（P1-2）

    @Test
    fun `persist keeps only written paths and de-duplicates`() {
        val raw = listOf("/cache/a.jpg", null, "", "  ", "/cache/b.jpg", "/cache/a.jpg")
        assertEquals(
            listOf("/cache/a.jpg", "/cache/b.jpg"),
            pendingAttachmentPathsToPersist(raw),
        )
    }

    @Test
    fun `restore drops missing files and blank entries`() {
        val existing = setOf("/cache/a.jpg", "/cache/b.jpg")
        assertEquals(
            listOf("/cache/a.jpg", "/cache/b.jpg"),
            pendingAttachmentPathsToRestore(
                listOf("/cache/a.jpg", "/cache/gone.jpg", "", "/cache/b.jpg"),
            ) { it in existing },
        )
    }

    @Test
    fun `restore of empty save list is empty`() {
        assertEquals(emptyList<String>(), pendingAttachmentPathsToRestore(emptyList()) { true })
    }

    // ---------------------------------------------------------------- 图片 LRU（P1-4）

    @Test
    fun `lru evicts least recently used entry`() {
        val cache = LruCache<String, String>(maxEntries = 2)
        cache.put("a", "1")
        cache.put("b", "2")
        // 命中 a 让它变"最近使用"
        assertEquals("1", cache.get("a"))
        cache.put("c", "3")
        // b 最久未用 → 被淘汰；a/c 保留
        assertNull(cache.get("b"))
        assertEquals("1", cache.get("a"))
        assertEquals("3", cache.get("c"))
        assertEquals(2, cache.size())
    }

    @Test
    fun `lru put existing key replaces value`() {
        val cache = LruCache<String, String>(maxEntries = 2)
        cache.put("a", "1")
        cache.put("a", "2")
        assertEquals("2", cache.get("a"))
        assertEquals(1, cache.size())
    }

    @Test
    fun `lru clear empties cache`() {
        val cache = LruCache<String, String>(maxEntries = 3)
        cache.put("a", "1")
        cache.put("b", "2")
        cache.clear()
        assertEquals(0, cache.size())
        assertNull(cache.get("a"))
    }

    @Test
    fun `lru rejects non-positive capacity`() {
        try {
            LruCache<String, String>(maxEntries = 0)
            fail("maxEntries<=0 必须被拒绝")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
