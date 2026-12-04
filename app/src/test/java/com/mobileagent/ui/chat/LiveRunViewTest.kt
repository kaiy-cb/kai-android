package com.mobileagent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Bug 2 回归：切会话导致实时状态与消息列表不同步时，历史绝不能被 take(0) 吃掉。
 */
class LiveRunViewTest {

    @Test
    fun `zero startCount must not wipe history (the blackout regression)`() {
        // 这正是旧实现里"切回会话后往上滑什么都没有"的那条路径
        assertEquals(10, frozenPrefixCount(0, 10))
        assertEquals(10, frozenPrefixCount(-3, 10))
    }

    @Test
    fun `missing startCount shows everything`() {
        assertEquals(10, frozenPrefixCount(null, 10))
    }

    @Test
    fun `valid startCount freezes the prefix`() {
        assertEquals(3, frozenPrefixCount(3, 10))
        assertEquals(0, frozenPrefixCount(0, 0))
        assertEquals(1, frozenPrefixCount(1, 1))
    }

    @Test
    fun `startCount beyond the list is clamped`() {
        assertEquals(10, frozenPrefixCount(20, 10))
    }

    @Test
    fun `anchor resolves by message key`() {
        val keys = listOf("u1", "a2", "t3", "u4")
        assertEquals(2, resolveAnchorIndex(keys, ScrollAnchor("t3", 24)))
        assertEquals(0, resolveAnchorIndex(keys, ScrollAnchor("u1", 0)))
    }

    @Test
    fun `deleted message key falls back to null`() {
        val keys = listOf("u1", "a2")
        assertNull(resolveAnchorIndex(keys, ScrollAnchor("t3", 10)))
        assertNull(resolveAnchorIndex(keys, null))
    }

    // ---- 思考卡状态：工具已经开始执行后，不能再显示"正在思考…" ----

    @Test
    fun `thinking is streaming only before text or tools start`() {
        assertTrue(isThinkingStreaming(live = true, running = true, text = "", toolCount = 0))
        // 正文开始输出：思考已经结束
        assertFalse(isThinkingStreaming(live = true, running = true, text = "答案", toolCount = 0))
        // 工具已经开始跑：思考同样早就结束了（用户反馈的"思考完了还显示正在思考"）
        assertFalse(isThinkingStreaming(live = true, running = true, text = "", toolCount = 1))
        // 任务结束或历史消息：永远不显示"正在思考"
        assertFalse(isThinkingStreaming(live = false, running = true, text = "", toolCount = 0))
        assertFalse(isThinkingStreaming(live = true, running = false, text = "", toolCount = 0))
    }

    // ---- 底部"正在思考"等待条：工具跑起来后不能还挂着 ----

    // ---- 工具调用组（KAI-03b） ----

    // ---- 新消息入场动画（KAI-09 A1）：只给刚发送的最后一条播 ----

    @Test
    fun `only fresh last user message animates`() {
        val now = 1_000_000L
        assertTrue(shouldAnimateUserMessage(createdAt = now - 300, isLast = true, now = now))
        assertFalse(shouldAnimateUserMessage(createdAt = now - 10_000, isLast = true, now = now))
        assertFalse(shouldAnimateUserMessage(createdAt = now - 300, isLast = false, now = now))
        assertFalse(shouldAnimateUserMessage(createdAt = 0, isLast = true, now = now))
        assertFalse(shouldAnimateUserMessage(createdAt = now + 5_000, isLast = true, now = now))
    }

    // ---- 断点继续（KAI-04）：有已保留内容才显示“继续生成” ----

    @Test
    fun `can continue only when previous answer kept something`() {
        fun assistant(text: String, thinking: String? = null) = DisplayItem.AssistantMsg(
            key = "a1", text = text, tools = emptyList(), thinking = thinking,
        )
        assertTrue(canContinueFrom(assistant("半截正文")))
        assertTrue(canContinueFrom(assistant("", thinking = "已经想了一半")))
        assertFalse(canContinueFrom(assistant("", thinking = null)))
        assertFalse(canContinueFrom(null))
        assertFalse(
            canContinueFrom(DisplayItem.UserMsg("u1", 1L, "继续")),
        )
    }

    @Test
    fun `single tool stays single, multiple tools group`() {
        assertFalse(shouldGroupToolCards(0))
        assertFalse(shouldGroupToolCards(1))
        assertTrue(shouldGroupToolCards(2))
        assertTrue(shouldGroupToolCards(5))
    }

    @Test
    fun `group title counts skills separately`() {
        val t = { name: String, key: String ->
            com.mobileagent.agent.ToolCard(key, name, "{}", com.mobileagent.agent.ToolStatus.OK, null, null)
        }
        assertEquals("工具调用 2 次", toolGroupTitle(listOf(t("run_shell", "1"), t("read_file", "2"))))
        assertEquals(
            "工具/技能调用 3 次（技能 1 次）",
            toolGroupTitle(listOf(t("run_shell", "1"), t("use_skill", "2"), t("read_file", "3"))),
        )
    }

    @Test
    fun `waiting indicator hides once thinking or tools start`() {
        assertTrue(isWaitingFirstToken(live = true, running = true, thinking = null, toolCount = 0))
        assertTrue(isWaitingFirstToken(live = true, running = true, thinking = "", toolCount = 0))
        // 思考已经流出来了：由思考卡负责展示
        assertFalse(isWaitingFirstToken(live = true, running = true, thinking = "想", toolCount = 0))
        // 工具已经开始跑：由工具卡负责展示
        assertFalse(isWaitingFirstToken(live = true, running = true, thinking = null, toolCount = 1))
        assertFalse(isWaitingFirstToken(live = false, running = true, thinking = null, toolCount = 0))
    }
}

