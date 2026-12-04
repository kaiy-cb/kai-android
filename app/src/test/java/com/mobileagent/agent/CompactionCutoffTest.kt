package com.mobileagent.agent

import com.mobileagent.data.db.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * 复审 P2：压缩切点不能落在 TOOL 消息上（否则保留区以孤立 tool_result 开头、
 * 摘要里又只有 tool_calls 没有结果）。切点必须回溯到带 tool_calls 的 assistant 之前。
 */
class CompactionCutoffTest {

    @Test
    fun `cutoff walks back out of a tool result block`() {
        val roles = listOf(
            MessageRole.USER,
            MessageRole.ASSISTANT,
            MessageRole.TOOL,
            MessageRole.TOOL,
            MessageRole.USER,
            MessageRole.ASSISTANT,
        )
        // 旧公式 6-2-1=3 正好落在 TOOL 上 → 回退到该工具调用所属 assistant 之前（下标 1），
        // 保证 assistant(tool_calls)+两条 tool 结果成对留在保留区。
        val keepStart = compactionCutoffIndex(roles, keepTail = 2)
        assertEquals(1, keepStart)
        assertEquals(MessageRole.ASSISTANT, roles[keepStart])
    }

    @Test
    fun `cutoff without tool messages keeps the original boundary`() {
        val roles = listOf(
            MessageRole.USER,
            MessageRole.ASSISTANT,
            MessageRole.USER,
            MessageRole.ASSISTANT,
            MessageRole.USER,
            MessageRole.ASSISTANT,
        )
        assertEquals(3, compactionCutoffIndex(roles, keepTail = 2))
    }

    @Test
    fun `cutoff never becomes zero when everything is a tool result`() {
        val roles = listOf(
            MessageRole.USER,
            MessageRole.TOOL,
            MessageRole.TOOL,
            MessageRole.TOOL,
            MessageRole.TOOL,
            MessageRole.TOOL,
        )
        val keepStart = compactionCutoffIndex(roles, keepTail = 2)
        assertEquals(1, keepStart)
        assertNotEquals(0, keepStart)
    }

    @Test
    fun `empty message list has no cutoff`() {
        assertEquals(0, compactionCutoffIndex(emptyList(), keepTail = 12))
    }
}
