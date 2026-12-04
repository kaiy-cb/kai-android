package com.mobileagent.ui.chat

import com.mobileagent.data.db.MessageRole
import com.mobileagent.data.db.MessageRow
import com.mobileagent.llm.LlmToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R4 复审修复的聊天层纯逻辑单测：
 * 1) 截图证据行不再破坏工具卡配对（A 有卡、参数在、IMG 不再吞 TOOL）；
 * 2) 发送指纹用 hash（同长度不同图不再互相当重复）；
 * 3) 连点去重可在删除/编辑后 reset；
 * 4) 「继续生成」只带卡点摘要，不带整段结构化 Markdown/原文；
 * 5) 语音双回调只追加一次。
 */
class R4ChatMessageLogicTest {

    private fun row(
        id: Long,
        role: String,
        content: String = "",
        toolCallId: String? = null,
        toolName: String? = null,
    ) = MessageRow(
        id = id,
        conversationId = 1L,
        role = role,
        content = content,
        toolCallId = toolCallId,
        toolName = toolName,
        createdAt = id,
    )

    // ---------------- planAssistantTurn：截图证据行合并 ----------------

    @Test
    fun `screenshot row between assistant and tool results no longer steals tool cards`() {
        val rows = listOf(
            row(1, MessageRole.USER, "做个页面"),
            row(2, MessageRole.ASSISTANT, "我先截图看看"),
            row(3, MessageRole.ASSISTANT, ""),                       // 纯截图证据行（attachments 路径）
            row(4, MessageRole.TOOL, "截图已保存", toolCallId = "c1", toolName = "screenshot"),
            row(5, MessageRole.TOOL, "构建成功", toolCallId = "c2", toolName = "run_shell"),
            row(6, MessageRole.ASSISTANT, "完成"),
        )
        val calls = listOf(
            LlmToolCall(id = "c1", name = "screenshot", arguments = "{}"),
            LlmToolCall(id = "c2", name = "run_shell", arguments = "{\"command\":\"gradle build\"}"),
        )
        val plan = planAssistantTurn(
            startIndex = 1,
            rows = rows,
            calls = calls,
            toolCallsOf = { emptyList() },
            imagePathsOf = { r -> if (r.id == 3L) listOf("/sdcard/shot1.png") else emptyList() },
        )
        assertEquals("两个工具结果都应归到 A（而不是被截图行吞掉）", listOf(4L, 5L), plan.toolRows.map { it.id })
        assertEquals(listOf("/sdcard/shot1.png"), plan.evidenceImages)
        assertEquals("下一条未消费行应是最后一条 assistant", 5, plan.endIndex)
    }

    @Test
    fun `assistant without calls still owns following orphan tool rows`() {
        val rows = listOf(
            row(1, MessageRole.ASSISTANT, "跑命令"),
            row(2, MessageRole.TOOL, "ok", toolCallId = "x", toolName = "run_shell"),
        )
        val plan = planAssistantTurn(0, rows, emptyList(), { emptyList() }, { emptyList() })
        assertEquals(listOf(2L), plan.toolRows.map { it.id })
        assertTrue(plan.evidenceImages.isEmpty())
    }

    @Test
    fun `foreign tool result stops the turn`() {
        val rows = listOf(
            row(1, MessageRole.ASSISTANT, "a"),
            row(2, MessageRole.TOOL, "mine", toolCallId = "c1"),
            row(3, MessageRole.TOOL, "other", toolCallId = "zzz"),
        )
        val calls = listOf(LlmToolCall(id = "c1", name = "t", arguments = "{}"))
        val plan = planAssistantTurn(0, rows, calls, { emptyList() }, { emptyList() })
        assertEquals(listOf(2L), plan.toolRows.map { it.id })
        assertEquals(2, plan.endIndex)
    }

    // ---------------- 发送指纹 / 去重 ----------------

    @Test
    fun `same length different images produce different fingerprints`() {
        val a = "A".repeat(100)
        val b = "B".repeat(100)
        val fa = sendFingerprint(1L, "hi", listOf(a), emptyList())
        val fb = sendFingerprint(1L, "hi", listOf(b), emptyList())
        assertNotEquals("同长度但内容不同不能算重复发送", fa, fb)
    }

    @Test
    fun `duplicate send guard reset allows immediate resend after deletion`() {
        val guard = DuplicateSendGuard(windowMs = 1_000L)
        val key = sendFingerprint(1L, "被删掉的消息", emptyList(), emptyList())
        assertTrue(guard.shouldAccept(key, 10_000L))
        assertFalse("1 秒内同 key 视为双击", guard.shouldAccept(key, 10_100L))
        guard.reset() // 删除/编辑消息后调用
        assertTrue("reset 后立刻重发必须允许", guard.shouldAccept(key, 10_200L))
    }

    // ---------------- 继续生成：只取卡点 ----------------

    @Test
    fun `continuation reason extracts only the blocking point from structured summary`() {
        val raw = "## 本轮未完成\n- 进度：已执行 6 步\n- 已完成：已产出阶段性结论\n" +
            "- 卡点：HTTP 401: Incorrect API key provided: sk-secret123456\n- 下一步：检查 Key"
        val reason = continuationReason(raw)
        assertTrue(reason != null && reason!!.contains("HTTP 401"))
        assertFalse("不能把整段 Markdown 塞进用户气泡", reason!!.contains("## "))
        assertFalse("不能把 Key 带进继续消息", reason!!.contains("sk-secret123456"))
    }

    @Test
    fun `continuation reason falls back to first line for plain text`() {
        assertEquals("网络中断，已生成的内容保留在上面。", continuationReason("网络中断，已生成的内容保留在上面。"))
        assertEquals(null, continuationReason(null))
        assertEquals(null, continuationReason("   "))
    }

    // ---------------- 语音双回调去重 ----------------

    @Test
    fun `repeated voice text within window is ignored`() {
        assertTrue(VoicePending.isRepeatedText("你好", "你好", lastAt = 1_000L, now = 1_500L))
        assertFalse("超过窗口可以再次说同一句", VoicePending.isRepeatedText("你好", "你好", lastAt = 1_000L, now = 9_000L))
        assertFalse("不同文本不算重复", VoicePending.isRepeatedText("你好", "再见", lastAt = 1_000L, now = 1_500L))
        assertFalse(VoicePending.isRepeatedText("你好", null, lastAt = 0L, now = 1_500L))
    }
}
