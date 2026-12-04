package com.mobileagent.ui.conversations

import com.mobileagent.data.db.ConversationEntity

/**
 * 会话列表搜索的纯逻辑（可单测，见 ConversationSearchTest）。
 *
 * 背景（审计 UI-P1-5）：DB 侧早就有 `searchMessageSnippets` 全文搜索，但界面从来没有调用，
 * 搜索框实际只过滤"标题 + 最后一条消息预览"。这里把三种命中合并成一处，
 * 保证列表过滤与行内预览展示用的是同一份判断。
 */

/**
 * 匹配：标题 / 最后一条消息预览 / 任意历史消息命中（messageHits 的 key 是会话 id）。
 * 查询为空时原样返回（保持列表排序）。
 */
internal fun filterConversations(
    conversations: List<ConversationEntity>,
    previews: Map<Long, String>,
    messageHits: Map<Long, String>,
    query: String,
): List<ConversationEntity> {
    val q = query.trim()
    if (q.isEmpty()) return conversations
    return conversations.filter { conv ->
        conv.title.contains(q, ignoreCase = true) ||
            previews[conv.id]?.contains(q, ignoreCase = true) == true ||
            messageHits.containsKey(conv.id)
    }
}

/** 行内预览：**只有搜索进行中（query 非空）**才用"命中：…"片段，否则显示最后一条消息。 */
internal fun conversationRowPreview(
    conversationId: Long,
    previews: Map<Long, String>,
    messageHits: Map<Long, String>,
    query: String,
): String? =
    if (query.isNotBlank()) {
        messageHits[conversationId]?.let { "命中：$it" } ?: previews[conversationId]
    } else {
        // 搜索已关闭：不能用残留的 hits，否则普通列表行会莫名其妙带"命中："前缀（审计 P1-5）
        previews[conversationId]
    }

/**
 * 搜索竞态守卫：只有"版本号仍是最新 + 查询词仍是当前查询"的结果才允许写入。
 *
 * VM 的 search() 是异步 DB 查询；用户快速改词/清空时旧请求可能后到，
 * 旧实现直接 `_searchHits.value = result` 会覆盖新结果（列表出现与当前查询无关的命中）。
 */
internal fun shouldApplySearchResult(
    resultVersion: Int,
    currentVersion: Int,
    resultQuery: String,
    currentQuery: String,
): Boolean = resultVersion == currentVersion && resultQuery == currentQuery
