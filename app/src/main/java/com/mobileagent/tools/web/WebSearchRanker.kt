package com.mobileagent.tools.web

/**
 * 搜索结果排序：**新鲜度 + 来源可信度**（2026-11-04 用户要求，借鉴大厂搜索工具的来源排序思路）。
 *
 * 原则：不推翻搜索引擎本身的相关性排序（引擎顺序就是相关性），只在其基础上做小幅加权：
 * 官方文档/代码仓库/标准组织略优先，太旧的结果略靠后；差距很大时才跨多档调整。
 * 纯函数，JVM 可测。
 */
object WebSearchRanker {

    data class Ranked(
        val hit: WebParser.SearchHit,
        val score: Double,
        /** 给模型看的来源标注，例如 "github.com · 3天前 · 代码仓库"。 */
        val note: String,
    )

    /** 可信来源：host 关键词 → (加分, 标签)。 */
    private val OFFICIAL_HOSTS = listOf(
        "docs." to "官方文档",
        "developer." to "官方文档",
        "developers." to "官方文档",
        "support." to "官方支持",
    )
    private val AUTHORITY_HOSTS = mapOf(
        "w3.org" to "标准组织",
        "ietf.org" to "标准组织",
        "rfc-editor.org" to "标准组织",
        "iana.org" to "标准组织",
        "iso.org" to "标准组织",
        "developer.android.com" to "官方文档",
        "source.android.com" to "官方文档",
        "googlesource.com" to "官方仓库",
        "github.com" to "代码仓库",
        "gitlab.com" to "代码仓库",
        "wikipedia.org" to "百科",
        "stackoverflow.com" to "技术问答",
        "superuser.com" to "技术问答",
        "serverfault.com" to "技术问答",
        "xda-developers.com" to "玩家社区",
        "medium.com" to "博客",
        "dev.to" to "博客",
        "zhihu.com" to "问答",
        "juejin.cn" to "博客",
        "csdn.net" to "博客",
        "blogspot.com" to "博客",
        "wordpress.com" to "博客",
    )
    private val LOW_TRUST_HOSTS = listOf(
        "baijiahao.baidu.com",
        "toutiao.com",
        "sohu.com",
        "163.com",
        "qq.com",
    )

    fun rank(hits: List<WebParser.SearchHit>, nowMs: Long = System.currentTimeMillis()): List<Ranked> {
        return hits.mapIndexed { index, hit ->
            val engineRelevance = (1.0 - (index.coerceAtMost(20) / 25.0)) // 引擎排序权重 1.0 → 0.2
            val (credScore, credLabel) = credibility(hit.url)
            val (freshScore, freshLabel) = freshness(hit.publishedAt, nowMs)
            val score = engineRelevance + credScore * 0.6 + freshScore * 0.4
            Ranked(
                hit = hit,
                score = score,
                note = buildNote(hit.url, freshLabel, credLabel),
            )
        }.sortedByDescending { it.score } // 稳定排序：分数相同保持引擎顺序
    }

    /** 域名 → 可信度（0~3 分）与标签。 */
    fun credibility(url: String): Pair<Double, String> {
        val host = hostOf(url)
        if (host.isEmpty()) return 0.0 to ""
        OFFICIAL_HOSTS.firstOrNull { host.startsWith(it.first) }?.let { return 2.6 to it.second }
        AUTHORITY_HOSTS.entries.firstOrNull { host == it.key || host.endsWith("." + it.key) }?.let {
            val score = when (it.value) {
                "代码仓库" -> 1.8
                "标准组织", "官方文档", "官方仓库", "官方支持" -> 2.4
                "百科", "技术问答" -> 1.6
                "玩家社区" -> 0.8
                else -> 0.6
            }
            return score to it.value
        }
        if (host.endsWith(".github.io")) return 1.2 to "项目主页"
        LOW_TRUST_HOSTS.any { host == it || host.endsWith(".$it") }?.let { return -0.4 to "低可信聚合站" }
        return 0.0 to ""
    }

    /** 发布时间 → 新鲜度（0~1）与标签；解析不了按"时间未知"给中性分。 */
    fun freshness(publishedAt: String?, nowMs: Long = System.currentTimeMillis()): Pair<Double, String> {
        val ts = parseTime(publishedAt) ?: return 0.35 to "时间未知"
        val ageDays = ((nowMs - ts) / 86_400_000L).coerceAtLeast(0)
        return when {
            ageDays <= 7 -> 1.0 to "本周"
            ageDays <= 30 -> 0.8 to "1个月内"
            ageDays <= 180 -> 0.6 to "半年内"
            ageDays <= 365 -> 0.4 to "1年内"
            else -> 0.2 to "较早"
        }
    }

    private fun parseTime(raw: String?): Long? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null
        runCatching { return java.time.Instant.parse(s).toEpochMilli() }
        // Bing RSS pubDate 是 RFC 1123（Tue, 04 Nov 2026 12:00:00 GMT）
        runCatching {
            return java.time.ZonedDateTime.parse(
                s,
                java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME,
            ).toInstant().toEpochMilli()
        }
        return null
    }

    private fun buildNote(url: String, fresh: String, cred: String): String = buildString {
        append(hostOf(url))
        if (fresh.isNotEmpty()) append(" · ").append(fresh)
        if (cred.isNotEmpty()) append(" · ").append(cred)
    }

    private fun hostOf(url: String): String = runCatching {
        java.net.URI(url).host.orEmpty()
    }.getOrDefault("")
}
