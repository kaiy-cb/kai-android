package com.mobileagent.data.repo

import com.mobileagent.llm.LlmMessage
import com.mobileagent.llm.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Anthropic / Gemini 都要求消息列表第一条是 user。
 * 历史按 token 预算裁剪、压缩摘要注入、云恢复之后，列表可能以 assistant/tool 开头 →
 * 官方直接 400（2026-10 协议审计 P1-2）。这里钉住"补齐首条 user"的行为。
 */
class ConversationStartRoleTest {

    @Test
    fun `assistant first message gets a synthetic user before it`() {
        val out = ensureConversationStartsWithUser(
            listOf(
                LlmMessage(Role.SYSTEM, "rules"),
                LlmMessage(Role.ASSISTANT, "上一轮的回复"),
                LlmMessage(Role.USER, "继续"),
            ),
        )
        assertEquals(Role.SYSTEM, out[0].role)
        assertEquals(Role.USER, out[1].role)
        assertEquals(Role.ASSISTANT, out[2].role)
        assertTrue(out[1].content.orEmpty().isNotBlank())
    }

    @Test
    fun `tool first message also gets a user prefix`() {
        val out = ensureConversationStartsWithUser(
            listOf(
                LlmMessage(Role.SYSTEM, "rules"),
                LlmMessage(Role.TOOL, "工具结果", toolCallId = "t1", toolName = "ls"),
            ),
        )
        assertEquals(Role.USER, out[1].role)
        assertEquals(Role.TOOL, out[2].role)
    }

    @Test
    fun `already valid history is untouched`() {
        val input = listOf(
            LlmMessage(Role.SYSTEM, "rules"),
            LlmMessage(Role.USER, "hi"),
            LlmMessage(Role.ASSISTANT, "hello"),
        )
        assertEquals(input, ensureConversationStartsWithUser(input))
    }

    @Test
    fun `only system messages are returned as is`() {
        val input = listOf(LlmMessage(Role.SYSTEM, "rules"))
        assertEquals(input, ensureConversationStartsWithUser(input))
        assertTrue(ensureConversationStartsWithUser(emptyList()).isEmpty())
    }
}
