package com.mobileagent.ui.conversations

import com.mobileagent.data.db.ConversationEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话搜索接线（Wave2-C / 审计 UI-P1-5）：
 * 搜索必须覆盖「标题 + 最后一条预览 + 历史消息命中」三者，且命中行优先展示命中片段。
 */
class ConversationSearchTest {

    private fun conv(id: Long, title: String) = ConversationEntity(
        id = id,
        title = title,
        createdAt = id,
        updatedAt = id,
    )

    private val conversations = listOf(
        conv(1, "重构聊天页"),
        conv(2, "抓包分析"),
        conv(3, "周报"),
    )

    @Test
    fun `blank query keeps original order`() {
        val result = filterConversations(conversations, emptyMap(), emptyMap(), "  ")
        assertEquals(listOf(1L, 2L, 3L), result.map { it.id })
    }

    @Test
    fun `title match works`() {
        val result = filterConversations(conversations, emptyMap(), emptyMap(), "聊天")
        assertEquals(listOf(1L), result.map { it.id })
    }

    @Test
    fun `last message preview match works`() {
        val previews = mapOf(3L to "本周完成：包体从 60MB 降到 6MB")
        val result = filterConversations(conversations, previews, emptyMap(), "包体")
        assertEquals(listOf(3L), result.map { it.id })
    }

    @Test
    fun `historical message hit matches even when title and preview do not`() {
        // 这是旧实现搜不到的场景：关键词只出现在历史消息里
        val hits = mapOf(2L to "…frida-server 版本 16.1.4 启动成功…")
        val result = filterConversations(conversations, emptyMap(), hits, "frida")
        assertEquals(listOf(2L), result.map { it.id })
    }

    @Test
    fun `no match returns empty`() {
        val result = filterConversations(conversations, emptyMap(), emptyMap(), "不存在的词")
        assertEquals(emptyList<ConversationEntity>(), result)
    }

    @Test
    fun `row preview prefers search hit snippet only while searching`() {
        val previews = mapOf(2L to "最后一条消息")
        val hits = mapOf(2L to "…命中片段…")
        // 搜索进行中：命中片段优先
        assertEquals("命中：…命中片段…", conversationRowPreview(2L, previews, hits, "frida"))
        // 搜索已关闭：哪怕 hits 残留也不能显示"命中："（审计 P1-5）
        assertEquals("最后一条消息", conversationRowPreview(2L, previews, hits, ""))
        assertEquals("最后一条消息", conversationRowPreview(2L, previews, emptyMap(), "frida"))
        assertNull(conversationRowPreview(3L, emptyMap(), emptyMap(), "frida"))
    }

    @Test
    fun `stale search result is dropped`() {
        // 版本号较旧 → 丢弃（旧查询慢返回）
        assertFalse(shouldApplySearchResult(1, 2, "a", "ab"))
        // 查询词已变 → 丢弃
        assertFalse(shouldApplySearchResult(2, 2, "a", "ab"))
        // 清空搜索后旧结果 → 丢弃
        assertFalse(shouldApplySearchResult(2, 3, "ab", ""))
        // 版本与查询都匹配才允许写入
        assertTrue(shouldApplySearchResult(3, 3, "ab", "ab"))
    }
}
