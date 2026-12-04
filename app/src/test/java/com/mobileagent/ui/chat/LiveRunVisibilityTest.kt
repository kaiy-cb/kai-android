package com.mobileagent.ui.chat

import com.mobileagent.data.db.MessageEntity
import com.mobileagent.data.db.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 任务运行期间的消息可见性：
 * 引导/排队续发是运行中插入的用户消息，必须**立刻**渲染出来；
 * 而已完成步骤的助手/工具消息仍然交给实时区，不能在列表里重复一份。
 */
class LiveRunViewTest2 {

    private fun m(id: Long, role: String, text: String = "t$id") = MessageEntity(
        id = id, conversationId = 1L, role = role, content = text, createdAt = id,
    )

    @Test
    fun userMessageInsertedDuringRunIsVisibleImmediately() {
        val msgs = listOf(
            m(1, MessageRole.USER),
            m(2, MessageRole.ASSISTANT),
            m(3, MessageRole.TOOL),
            m(4, MessageRole.USER, "先停下"),   // 运行中插入的引导
        )
        val visible = visibleDuringRun(msgs, startCount = 3)
        assertEquals(listOf(1L, 2L, 3L, 4L), visible.map { it.id })
    }

    @Test
    fun assistantAndToolBeyondPrefixStayHidden() {
        val msgs = listOf(
            m(1, MessageRole.USER),
            m(2, MessageRole.ASSISTANT),   // 本轮第 1 步（实时区自己画）
            m(3, MessageRole.TOOL),
        )
        val visible = visibleDuringRun(msgs, startCount = 1)
        assertEquals(listOf(1L), visible.map { it.id })
    }

    @Test
    fun invalidStartCountFallsBackToAll() {
        val msgs = listOf(m(1, MessageRole.USER), m(2, MessageRole.ASSISTANT))
        assertEquals(listOf(1L, 2L), visibleDuringRun(msgs, 0).map { it.id })
        assertEquals(listOf(1L, 2L), visibleDuringRun(msgs, null).map { it.id })
    }

    @Test
    fun lightweightMessageRowOverloadKeepsTheSameSemantics() {
        // P0-8：聊天页改用轻量投影 MessageRow；可见性/冻结前缀语义必须与 Entity 版一致。
        fun r(id: Long, role: String) = com.mobileagent.data.db.MessageRow(
            id = id, conversationId = 1L, role = role, content = "t$id", createdAt = id,
        )
        val rows = listOf(
            r(1, MessageRole.USER),
            r(2, MessageRole.ASSISTANT),
            r(3, MessageRole.TOOL),
            r(4, MessageRole.USER),
        )
        assertEquals(listOf(1L, 2L, 3L, 4L), visibleDuringRunRows(rows, startCount = 3).map { it.id })
        assertEquals(listOf(1L), visibleDuringRunRows(rows.take(3), startCount = 1).map { it.id })
        assertEquals(listOf(1L, 2L, 3L, 4L), visibleDuringRunRows(rows, startCount = null).map { it.id })
    }
}
