package com.mobileagent.tools.web

/**
 * 同一对话内的网页缓存（2026-11-04 用户要求：避免重复抓）。
 *
 * 只按"进程内 + 会话"隔离：不同对话不共享（避免 A 对话的网页串到 B 对话）；
 * TTL 10 分钟、每对话最多 12 页、最多保留 20 个对话，超出按最近最少使用淘汰。
 * 纯内存、线程安全、可注入时钟，JVM 可测。
 */
class WebPageCache(
    private val ttlMs: Long = 10 * 60 * 1000L,
    private val maxPerConversation: Int = 12,
    private val maxConversations: Int = 20,
    private val now: () -> Long = { System.currentTimeMillis() },
) {

    data class Page(
        val url: String,
        /** 原始响应体（JSON 需要它做字段提取；HTML 也保留一份供标题解析）。 */
        val body: String,
        val fetchedAtMs: Long,
    )

    private val cache = object : LinkedHashMap<Long, LinkedHashMap<String, Page>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, LinkedHashMap<String, Page>>?): Boolean =
            size > maxConversations
    }

    @Synchronized
    fun get(conversationId: Long?, url: String): Page? {
        val key = conversationId ?: 0L
        val bucket = cache[key] ?: return null
        val page = bucket[normalize(url)] ?: return null
        if (now() - page.fetchedAtMs > ttlMs) {
            bucket.remove(normalize(url))
            return null
        }
        return page
    }

    @Synchronized
    fun put(conversationId: Long?, url: String, body: String) {
        val key = conversationId ?: 0L
        val bucket = cache.getOrPut(key) { LinkedHashMap() }
        bucket[normalize(url)] = Page(url = normalize(url), body = body, fetchedAtMs = now())
        while (bucket.size > maxPerConversation) {
            val eldest = bucket.keys.firstOrNull() ?: break
            bucket.remove(eldest)
        }
    }

    @Synchronized
    fun clear() {
        cache.clear()
    }

    /** 归一化：去掉 fragment / 末尾斜杠，查询参数保留（很多页面靠 query 区分内容）。 */
    fun normalize(url: String): String {
        val cleaned = url.trim().substringBefore('#')
        return if (cleaned.endsWith("/") && cleaned.length > 8) cleaned.dropLast(1) else cleaned
    }
}
