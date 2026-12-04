package com.mobileagent.ui.chat

import com.mobileagent.agent.ToolCard
import com.mobileagent.agent.ToolStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantRunMergeTest {

    private fun assistant(
        key: String,
        text: String = "",
        tools: List<ToolCard> = emptyList(),
        live: Boolean = false,
        stats: String? = null,
        thinking: String? = null,
        messageId: Long = 0,
    ) = DisplayItem.AssistantMsg(
        key = key,
        messageId = messageId,
        text = text,
        tools = tools,
        live = live,
        thinking = thinking,
        stats = stats,
    )

    private fun tool(name: String = "run_shell") =
        ToolCard("k-" + name, name, "{}", ToolStatus.OK, "ok", 120)

    @Test
    fun `steps with tools stay separate and keep answer-tool interleaving`() {
        val items = listOf(
            assistant("a1", text = "第一段", tools = listOf(tool("read_file")), messageId = 1L),
            assistant("a2", text = "第二段", tools = listOf(tool("run_shell")), stats = "耗时 1.2s", messageId = 2L),
            assistant("a3", text = "第三段", messageId = 3L),
        )
        val merged = mergeAssistantRuns(items)
        // 有工具调用的步骤必须保持独立：用户要的是「回答1 → 工具1 → 回答2 → 工具2」
        assertEquals(3, merged.size)
        assertEquals("第一段", (merged[0] as DisplayItem.AssistantMsg).text)
        assertEquals(1, (merged[0] as DisplayItem.AssistantMsg).tools.size)
        assertEquals("第二段", (merged[1] as DisplayItem.AssistantMsg).text)
        assertEquals(1, (merged[1] as DisplayItem.AssistantMsg).tools.size)
        assertEquals("第三段", (merged[2] as DisplayItem.AssistantMsg).text)
    }

    @Test
    fun `pure text steps still merge into one block`() {
        val items = listOf(
            assistant("a1", text = "第一段", messageId = 1L),
            assistant("a2", text = "第二段", stats = "耗时 1.2s", messageId = 2L),
        )
        val merged = mergeAssistantRuns(items)
        assertEquals(1, merged.size)
        val block = merged.first() as DisplayItem.AssistantMsg
        assertEquals("第一段\n\n第二段", block.text)
        assertEquals("耗时 1.2s", block.stats)
        assertEquals(2L, block.messageId)
    }

    @Test
    fun `user message breaks the run`() {
        val items = listOf(
            assistant("a1", text = "回答一"),
            DisplayItem.UserMsg("u1", 10L, "问题二"),
            assistant("a2", text = "回答二"),
        )
        val merged = mergeAssistantRuns(items)
        assertEquals(3, merged.size)
        assertTrue(merged[1] is DisplayItem.UserMsg)
    }

    @Test
    fun `live messages do not merge into history blocks`() {
        val items = listOf(
            assistant("a1", text = "历史回答"),
            assistant("live-1", text = "流式中", live = true, tools = listOf(tool())),
        )
        val merged = mergeAssistantRuns(items)
        assertEquals(2, merged.size)
        assertEquals("历史回答", (merged[0] as DisplayItem.AssistantMsg).text)
        assertTrue((merged[1] as DisplayItem.AssistantMsg).live)
        assertEquals(1, (merged[1] as DisplayItem.AssistantMsg).tools.size)
    }

    @Test
    fun `thinking concatenates and blank thinking becomes null`() {
        val items = listOf(
            assistant("a1", thinking = "想第一步"),
            assistant("a2", thinking = "  "),
        )
        val block = mergeAssistantRuns(items).first() as DisplayItem.AssistantMsg
        assertEquals("想第一步", block.thinking)

        val onlyBlank = mergeAssistantRuns(
            listOf(assistant("b1", thinking = " "), assistant("b2", text = "正文")),
        ).first() as DisplayItem.AssistantMsg
        assertNull(onlyBlank.thinking)
        assertEquals("正文", onlyBlank.text)
    }

    @Test
    fun `non assistant items pass through unchanged`() {
        val items = listOf(
            DisplayItem.NoticeMsg("n1", "通知"),
            assistant("a1"),
            DisplayItem.ErrorMsg("e1", "错误"),
        )
        assertEquals(items, mergeAssistantRuns(items))
    }
}
