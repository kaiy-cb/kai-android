package com.mobileagent.tools.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 搜索结果按新鲜度/来源可信度排序（2026-11-04 用户要求）。 */
class WebSearchRankerTest {

    private val now = java.time.ZonedDateTime.parse("2026-11-04T12:00:00Z").toInstant().toEpochMilli()

    private fun hit(title: String, url: String, published: String? = null) =
        WebParser.SearchHit(title, url, "snippet", published)

    @Test
    fun freshOfficialDocOutranksOldBlog() {
        val oldBlog = hit("旧博客", "https://someblog.example.com/post", "Mon, 01 Jan 2020 00:00:00 GMT")
        val freshDocs = hit("官方文档", "https://docs.example.com/guide", "Tue, 03 Nov 2026 00:00:00 GMT")
        // 引擎顺序把博客放第一，但新鲜官方文档应该被提前
        val ranked = WebSearchRanker.rank(listOf(oldBlog, freshDocs), now)
        assertEquals("官方文档", ranked.first().hit.title)
        assertTrue(ranked.first().note.contains("官方文档"))
    }

    @Test
    fun sameDomainFresherWinsAndNotesMetadata() {
        val older = hit("旧文章", "https://example.com/a", "Mon, 01 Jan 2024 00:00:00 GMT")
        val newer = hit("新文章", "https://example.com/b", "Tue, 03 Nov 2026 00:00:00 GMT")
        val ranked = WebSearchRanker.rank(listOf(older, newer), now)
        assertEquals("新文章", ranked.first().hit.title)
        assertTrue(ranked.first().note.contains("本周"))
        assertTrue(ranked.first().note.contains("example.com"))
    }

    @Test
    fun githubIsCredibleAndUnknownDateNeutral() {
        val unknownBlog = hit("无日期博客", "https://unknown.example.com/x")
        val github = hit("GitHub Release", "https://github.com/owner/repo/releases", "Tue, 03 Nov 2026 00:00:00 GMT")
        val ranked = WebSearchRanker.rank(listOf(unknownBlog, github), now)
        assertEquals("GitHub Release", ranked.first().hit.title)
        assertTrue(ranked.first().note.contains("代码仓库"))
        // 时间未知不至于被压到没有标签：仍有"时间未知"标注
        val note = ranked.first { it.hit.title == "无日期博客" }.note
        assertTrue(note.contains("时间未知"))
    }

    @Test
    fun topLevelDomainTrustScoresAreSane() {
        assertTrue(WebSearchRanker.credibility("https://github.com/a").first > 1.0)
        assertTrue(WebSearchRanker.credibility("https://developer.android.com/x").first > 2.0)
        assertTrue(WebSearchRanker.credibility("https://baijiahao.baidu.com/x").first < 0.0)
        assertEquals(0.0, WebSearchRanker.credibility("junk").first, 0.001)
    }
}
