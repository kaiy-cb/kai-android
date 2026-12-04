package com.mobileagent.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 浏览器书签/标签/下载的纯逻辑测试。
 *
 * 这些是"用户资产"：收藏丢了、标签串位、文件名带 `../` 都是会被投诉的问题，
 * 所以规则必须能脱离 Android 环境单独验证。
 */
class BrowserStoreTest {

    private fun tab(id: String, url: String = "https://a.com", title: String = "A") =
        BrowserStore.Tab(id, url, title, 0)

    // ---------------------------------------------------------------- 书签

    @Test
    fun `重复收藏同一地址不会加第二条`() {
        val (list, added) = BrowserStore.addBookmark(emptyList(), "https://a.com", "A", 1)
        assertTrue(added)
        val (again, added2) = BrowserStore.addBookmark(list, "https://a.com", "A 改名", 2)
        assertFalse(added2)
        assertEquals(1, again.size)
        assertEquals("A", again.first().title)
    }

    @Test
    fun `空地址不收藏`() {
        val (list, added) = BrowserStore.addBookmark(emptyList(), "   ", "x", 1)
        assertFalse(added)
        assertTrue(list.isEmpty())
    }

    @Test
    fun `书签超过上限丢最旧的`() {
        var list = emptyList<BrowserStore.Bookmark>()
        repeat(BrowserStore.MAX_BOOKMARKS + 5) { i ->
            list = BrowserStore.addBookmark(list, "https://site$i.com", "s$i", i.toLong()).first
        }
        assertEquals(BrowserStore.MAX_BOOKMARKS, list.size)
        assertFalse("最旧的应被丢弃", list.any { it.url == "https://site0.com" })
    }

    @Test
    fun `收藏与删除按地址精确匹配`() {
        var list = BrowserStore.addBookmark(emptyList(), "https://a.com/x", "X", 1).first
        list = BrowserStore.addBookmark(list, "https://a.com/y", "Y", 2).first
        assertTrue(BrowserStore.isBookmarked(list, "https://a.com/x"))
        list = BrowserStore.removeBookmark(list, "https://a.com/x")
        assertFalse(BrowserStore.isBookmarked(list, "https://a.com/x"))
        assertTrue(BrowserStore.isBookmarked(list, "https://a.com/y"))
    }

    @Test
    fun `只允许收藏网页地址`() {
        assertTrue(BookmarkRules.isBookmarkable("https://example.com"))
        assertTrue(BookmarkRules.isBookmarkable("http://127.0.0.1:8080"))
        assertFalse(BookmarkRules.isBookmarkable("file:///sdcard/a.html"))
        assertFalse(BookmarkRules.isBookmarkable("about:blank"))
        assertFalse(BookmarkRules.isBookmarkable("javascript:alert(1)"))
        assertFalse(BookmarkRules.isBookmarkable(null))
    }

    // ---------------------------------------------------------------- 标签

    @Test
    fun `同 id 更新标签不会新增`() {
        var list = BrowserStore.upsertTab(emptyList(), tab("t1"))
        list = BrowserStore.upsertTab(list, tab("t1", "https://b.com", "B"))
        assertEquals(1, list.size)
        assertEquals("https://b.com", list.first().url)
    }

    @Test
    fun `标签更新时空值不覆盖已有地址`() {
        var list = BrowserStore.upsertTab(emptyList(), tab("t1"))
        list = BrowserStore.upsertTab(list, tab("t1", "", ""))
        assertEquals("https://a.com", list.first().url)
        assertEquals("A", list.first().title)
    }

    @Test
    fun `关闭标签后切到相邻标签`() {
        val list = listOf(tab("a"), tab("b"), tab("c"))
        // 和 Chrome 一致：关掉中间/第一个 → 切到右边那个；关掉最后一个 → 切到左边
        assertEquals("b", BrowserStore.tabAfterClose(list, "a")?.id)
        assertEquals("b", BrowserStore.tabAfterClose(list, "c")?.id)
        assertEquals("c", BrowserStore.tabAfterClose(list, "b")?.id)
        assertNull("关掉最后一个应返回 null", BrowserStore.tabAfterClose(listOf(tab("only")), "only"))
    }

    @Test
    fun `标签数量有上限`() {
        var list = emptyList<BrowserStore.Tab>()
        repeat(BrowserStore.MAX_TABS + 3) { i -> list = BrowserStore.upsertTab(list, tab("t$i")) }
        assertEquals(BrowserStore.MAX_TABS, list.size)
    }

    // ---------------------------------------------------------------- 下载

    @Test
    fun `下载文件名去掉查询串与非法字符`() {
        assertEquals("a.apk", BrowserStore.fileNameFromUrl("https://x.com/a.apk?token=1"))
        assertEquals("a.so", BrowserStore.fileNameFromUrl("https://x.com/path/a.so#frag"))
        assertEquals("download", BrowserStore.fileNameFromUrl("https://x.com/"))
        // 路径里的斜杠只取最后一段（不能让 ../ 或子路径进文件名）
        assertEquals("passwd", BrowserStore.fileNameFromUrl("https://x.com//etc/passwd"))
        assertFalse(BrowserStore.fileNameFromUrl("https://x.com/a/../../b").contains(".."))
    }

    @Test
    fun `下载记录超过上限丢最旧的`() {
        var list = emptyList<BrowserStore.DownloadRecord>()
        repeat(BrowserStore.MAX_DOWNLOADS + 2) { i ->
            list = BrowserStore.addDownload(
                list,
                BrowserStore.DownloadRecord("https://x/$i", "f$i", "/tmp/f$i", 1, true, "", i.toLong()),
            )
        }
        assertEquals(BrowserStore.MAX_DOWNLOADS, list.size)
        assertFalse(list.any { it.fileName == "f0" })
    }
}
