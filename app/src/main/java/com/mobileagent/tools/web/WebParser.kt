package com.mobileagent.tools.web

/**
 * 搜索结果与网页正文的纯解析逻辑（不联网，可单测）。
 *
 * 搜索走两条免密钥通道：
 * 1. Bing 的 RSS 输出（结构稳定，国内基本可达）；
 * 2. DuckDuckGo 的 html 端点（作为兜底）。
 */
object WebParser {

    data class SearchHit(
        val title: String,
        val url: String,
        val snippet: String,
        /** 发布时间（Bing RSS 的 pubDate 原文；DDG/无日期为 null）。 */
        val publishedAt: String? = null,
    )

    private val TAG_RE = Regex("<[^>]+>")
    private val SCRIPT_RE = Regex("(?is)<script.*?</script>")
    private val STYLE_RE = Regex("(?is)<style.*?</style>")
    private val NOSCRIPT_RE = Regex("(?is)<noscript.*?</noscript>")
    private val BLOCK_END_RE = Regex("(?i)</(p|div|li|tr|h[1-6]|section|article|br)>")
    private val BR_RE = Regex("(?i)<br\\s*/?>")
    private val BLANK_RE = Regex("\\n{3,}")

    /** 把 HTML 变成可读纯文本：去脚本样式、块级标签转换行、解实体、压缩空行。 */
    fun htmlToText(html: String): String {
        var s = html
        s = SCRIPT_RE.replace(s, " ")
        s = STYLE_RE.replace(s, " ")
        s = NOSCRIPT_RE.replace(s, " ")
        s = s.replace("<!--", " ").replace("-->", " ")
        s = BR_RE.replace(s, "\n")
        s = BLOCK_END_RE.replace(s, "\n")
        s = TAG_RE.replace(s, "")
        s = decodeEntities(s)
        s = s.replace("\r", "")
        s = s.lineSequence().joinToString("\n") { it.trim() }
        s = Regex("[ \\t]{2,}").replace(s, " ")
        s = BLANK_RE.replace(s, "\n\n")
        return s.trim()
    }

    fun titleOf(html: String): String? =
        Regex("(?is)<title[^>]*>(.*?)</title>").find(html)?.groupValues?.get(1)
            ?.let { decodeEntities(TAG_RE.replace(it, "")).trim() }
            ?.takeIf { it.isNotEmpty() }

    fun decodeEntities(input: String): String {
        var s = input
        val named = mapOf(
            "&nbsp;" to " ", "&amp;" to "&", "&lt;" to "<", "&gt;" to ">", "&quot;" to "\"",
            "&#39;" to "'", "&apos;" to "'", "&mdash;" to "—", "&ndash;" to "–", "&hellip;" to "…",
        )
        named.forEach { (k, v) -> s = s.replace(k, v) }
        s = Regex("&#(\\d+);").replace(s) { m ->
            m.groupValues[1].toIntOrNull()?.let { code -> String(Character.toChars(code)) } ?: ""
        }
        s = Regex("&#[xX]([0-9a-fA-F]+);").replace(s) { m ->
            m.groupValues[1].toIntOrNull(16)?.let { code -> String(Character.toChars(code)) } ?: ""
        }
        return s
    }

    /** 解析 Bing 的 RSS 搜索输出。 */
    fun parseBingRss(xml: String): List<SearchHit> {        val items = Regex("(?is)<item>(.*?)</item>").findAll(xml).map { it.groupValues[1] }
        return items.mapNotNull { item ->
            val title = tag(item, "title") ?: return@mapNotNull null
            val link = tag(item, "link") ?: return@mapNotNull null
            val desc = tag(item, "description").orEmpty()
            val published = tag(item, "pubDate")?.takeIf { it.isNotBlank() }
            SearchHit(decodeEntities(title), link.trim(), htmlToText(decodeEntities(desc)), published)
        }.toList()
    }

    /** 解析 DuckDuckGo html 端点（兜底通道）。 */
    fun parseDuckDuckGo(html: String): List<SearchHit> {
        val titleRe = Regex("(?is)class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>")
        val snippetRe = Regex("(?is)class=\"result__snippet\"[^>]*>(.*?)</a>")
        val snippets = snippetRe.findAll(html).map { htmlToText(it.groupValues[1]) }.toList()
        return titleRe.findAll(html).mapIndexed { index, m ->
            SearchHit(
                title = htmlToText(m.groupValues[2]),
                url = decodeEntities(m.groupValues[1]),
                snippet = snippets.getOrElse(index) { "" },
            )
        }.toList()
    }

    /** 同一篇被不同站点/参数重复收录时去重（按 host+path 归一化）。 */
    fun dedupeSearchHits(hits: List<SearchHit>): List<SearchHit> {
        val seen = HashSet<String>()
        return hits.filter { hit ->
            val key = runCatching {
                val u = java.net.URI(hit.url)
                (u.host.orEmpty().lowercase() + u.path.orEmpty().trimEnd('/')).ifEmpty { hit.url }
            }.getOrDefault(hit.url)
            seen.add(key)
        }
    }

    private fun tag(item: String, name: String): String? =
        Regex("(?is)<$name>(.*?)</$name>").find(item)?.groupValues?.get(1)
            ?.replace("<![CDATA[", "")?.replace("]]>", "")?.trim()
}
