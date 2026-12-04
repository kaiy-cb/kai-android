package com.mobileagent.agent

import com.mobileagent.data.db.MessageEntity
import com.mobileagent.data.db.MessageRole
import com.mobileagent.llm.LlmToolCall
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 压缩转录要把"工具事实"保留下来（审计 P2-10）：
 * 以前纯 take(400) 截断会丢掉工具名/参数/成败，长任务压缩后模型只能重复劳动。
 */
class CompactionTranscriptTest {

    private fun message(
        id: Long,
        role: String,
        content: String,
        toolName: String? = null,
        toolOk: Boolean? = null,
    ) = MessageEntity(
        id = id,
        conversationId = 1,
        role = role,
        content = content,
        toolName = toolName,
        toolOk = toolOk,
        createdAt = id,
    )

    @Test
    fun `tool calls and outcomes are preserved in transcript`() {
        val assistant = message(2, MessageRole.ASSISTANT, "我先看看目录")
        val tool = message(3, MessageRole.TOOL, "a.txt\nb.txt", toolName = "list_dir", toolOk = true)
        val text = buildCompactionTranscript(
            summary = null,
            messages = listOf(message(1, MessageRole.USER, "列目录"), assistant, tool),
            toolCallsOf = { m ->
                if (m.id == 2L) {
                    listOf(LlmToolCall("t1", "list_dir", """{"path":"/sdcard"}"""))
                } else {
                    emptyList()
                }
            },
        )
        assertTrue("保留工具名", text.contains("list_dir"))
        assertTrue("保留参数", text.contains("/sdcard"))
        assertTrue("保留成败", text.contains("成功"))
        assertTrue("保留用户原话", text.contains("列目录"))
    }

    @Test
    fun `existing summary is kept and long bodies are clipped`() {
        val long = "x".repeat(2_000)
        val text = buildCompactionTranscript(
            summary = "此前的摘要内容",
            messages = listOf(message(1, MessageRole.USER, long)),
            toolCallsOf = { emptyList() },
        )
        assertTrue(text.contains("此前的摘要"))
        assertTrue(text.contains("此前的摘要内容"))
        // 单条正文被裁到 300 字，不会把整段 2000 字都塞进去
        assertTrue(text.length < 1_000)
    }

    @Test
    fun `failed tool result is marked as failure`() {
        val text = buildCompactionTranscript(
            summary = null,
            messages = listOf(message(1, MessageRole.TOOL, "permission denied", toolName = "run_shell", toolOk = false)),
            toolCallsOf = { emptyList() },
        )
        assertTrue(text.contains("失败"))
        assertFalse(text.contains("成功"))
    }

    // ---------- Wave2-A：首尾截断（头部目标/尾部最新进展与报错都要在） ----------

    @Test
    fun `long body keeps both head and tail`() {
        val body = "开头目标：做一个页面" + "x".repeat(2_000) + "结尾结论：已完成一半"
        val text = buildCompactionTranscript(
            summary = null,
            messages = listOf(message(1, MessageRole.USER, body)),
            toolCallsOf = { emptyList() },
        )
        assertTrue("头部要保留（用户目标）", text.contains("开头目标"))
        assertTrue("尾部要保留（最新进展）", text.contains("结尾结论"))
        // 中间被省略，不该把 2000 字全塞进来
        assertTrue(text.length < 1_200)
    }

    @Test
    fun `failed tool result keeps its tail (exit code and error at end)`() {
        val body = "x".repeat(2_000) + "  exit=1 [stderr] permission denied at line 42"
        val text = buildCompactionTranscript(
            summary = null,
            messages = listOf(message(1, MessageRole.TOOL, body, toolName = "run_shell", toolOk = false)),
            toolCallsOf = { emptyList() },
        )
        assertTrue("失败原因在尾部，必须保留：" + text.takeLast(400), text.contains("permission denied"))
    }
}
