package com.mobileagent.tools.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebParserTest {

    @Test
    fun htmlToTextStripsScriptAndStyle() {
        val html = "<html><head><style>body{color:red}</style><script>var a=1;</script></head>" +
            "<body><h1>标题</h1><p>第一段</p><p>第二段</p></body></html>"
        val text = WebParser.htmlToText(html)
        assertTrue(text.contains("标题"))
        assertTrue(text.contains("第一段"))
        assertTrue(text.contains("第二段"))
        assertTrue(!text.contains("color:red"))
        assertTrue(!text.contains("var a=1"))
    }

    @Test
    fun htmlToTextConvertsBlocksToNewlinesAndCollapses() {
        val text = WebParser.htmlToText("<div>a</div><div>b</div><br><div>c</div>")
        // 块级标签各自成行，且不掺杂空白行/垃圾字符
        assertEquals(listOf("a", "b", "c"), text.lines().map { it.trim() }.filter { it.isNotEmpty() })
    }

    @Test
    fun decodeEntitiesHandlesNamedAndNumeric() {
        assertEquals("a & b < c > d \"e\" 'f'", WebParser.decodeEntities("a &amp; b &lt; c &gt; d &quot;e&quot; &#39;f&#39;"))
        assertEquals("中", WebParser.decodeEntities("&#20013;"))
        assertEquals("中", WebParser.decodeEntities("&#x4e2d;"))
    }

    @Test
    fun titleIsExtractedAndCleaned() {
        assertEquals("Hello & 世界", WebParser.titleOf("<html><head><title>Hello &amp; 世界</title></head></html>"))
    }

    @Test
    fun bingRssIsParsed() {
        val xml = "<rss><channel><item><title>Frida 安装 &amp; 使用</title>" +
            "<link>https://example.com/frida</link><description>&lt;b&gt;步骤&lt;/b&gt;说明</description>" +
            "</item><item><title>第二篇</title><link>https://example.com/2</link>" +
            "<description>摘要</description></item></channel></rss>"
        val hits = WebParser.parseBingRss(xml)
        assertEquals(2, hits.size)
        assertEquals("Frida 安装 & 使用", hits[0].title)
        assertEquals("https://example.com/frida", hits[0].url)
        assertEquals("步骤说明", hits[0].snippet)
    }

    @Test
    fun duckDuckGoHtmlIsParsedAsFallback() {
        val html = "<a class=\"result__a\" href=\"https://a.com/x\">第一<t>b</t>条</a>" +
            "<a class=\"result__snippet\">摘要一</a>" +
            "<a class=\"result__a\" href=\"https://b.com/y\">第二条</a>"
        val hits = WebParser.parseDuckDuckGo(html)
        assertEquals(2, hits.size)
        assertEquals("https://a.com/x", hits[0].url)
        assertEquals("第一b条", hits[0].title)
        assertEquals("摘要一", hits[0].snippet)
        assertEquals("", hits[1].snippet)
    }

    @Test
    fun emptyOrJunkInputIsSafe() {
        assertEquals("", WebParser.htmlToText(""))
        assertTrue(WebParser.parseBingRss("not xml").isEmpty())
        assertTrue(WebParser.parseDuckDuckGo("<html>nothing</html>").isEmpty())
    }

    @Test
    fun searchHitsAreDedupedByHostAndPath() {
        val hits = listOf(
            WebParser.SearchHit("A", "https://example.com/doc", "a"),
            // 同 host+path，不同 query/fragment → 视为重复
            WebParser.SearchHit("A2", "https://example.com/doc?utm=1#section", "a2"),
            WebParser.SearchHit("B", "https://example.com/other", "b"),
            WebParser.SearchHit("C", "https://another.com/doc", "c"),
        )
        val out = WebParser.dedupeSearchHits(hits)
        assertEquals(3, out.size)
        assertEquals(listOf("A", "B", "C"), out.map { it.title })
    }
}
