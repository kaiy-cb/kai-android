package com.mobileagent.data.repo

import com.mobileagent.data.db.MessageEntity
import com.mobileagent.data.db.MessageRole
import com.mobileagent.llm.LlmToolCall
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class ToolPairingSanitizeTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(LlmToolCall.serializer())
    private var nextId = 1L

    private fun msg(
        role: String,
        content: String = "",
        toolCalls: List<LlmToolCall> = emptyList(),
        toolCallId: String? = null,
    ) = MessageEntity(
        id = nextId++,
        conversationId = 1,
        role = role,
        content = content,
        toolCallsJson = if (toolCalls.isEmpty()) null else json.encodeToString(serializer, toolCalls),
        toolCallId = toolCallId,
        createdAt = System.currentTimeMillis(),
    )

    @Test
    fun `complete tool pair is kept`() {
        val messages = listOf(
            msg(MessageRole.USER, "hi"),
            msg(MessageRole.ASSISTANT, "calling", listOf(LlmToolCall("c1", "list_dir", "{}"))),
            msg(MessageRole.TOOL, "result", toolCallId = "c1"),
            msg(MessageRole.ASSISTANT, "done"),
        )
        val cleaned = ConversationRepository.sanitizeToolPairing(messages)
        assertEquals(4, cleaned.size)
    }

    @Test
    fun `interrupted task with orphan tool_call is dropped`() {
        // 复现真实 bug：用户中途停止 → assistant 有 tool_calls 但没有对应 tool 结果
        val messages = listOf(
            msg(MessageRole.USER, "看看下载目录"),
            msg(MessageRole.ASSISTANT, "我来看看", listOf(LlmToolCall("c1", "list_dir", """{"path":"/sdcard/Download"}"""))),
            // tool 结果缺失（任务被中断）
        )
        val cleaned = ConversationRepository.sanitizeToolPairing(messages)
        assertEquals(1, cleaned.size)
        assertEquals(MessageRole.USER, cleaned[0].role)
    }

    @Test
    fun `partially responded tool calls are dropped entirely`() {
        val messages = listOf(
            msg(MessageRole.USER, "do two things"),
            msg(
                MessageRole.ASSISTANT,
                null ?: "",
                listOf(
                    LlmToolCall("c1", "list_dir", "{}"),
                    LlmToolCall("c2", "run_shell", "{}"),
                ),
            ),
            msg(MessageRole.TOOL, "r1", toolCallId = "c1"),
            // c2 的结果缺失
        )
        val cleaned = ConversationRepository.sanitizeToolPairing(messages)
        assertEquals(1, cleaned.size)
    }

    @Test
    fun `orphan tool message without preceding assistant is dropped`() {
        val messages = listOf(
            msg(MessageRole.USER, "hi"),
            msg(MessageRole.TOOL, "lost result", toolCallId = "c0"),
            msg(MessageRole.ASSISTANT, "hello"),
        )
        val cleaned = ConversationRepository.sanitizeToolPairing(messages)
        assertEquals(2, cleaned.size)
        assertEquals(MessageRole.USER, cleaned[0].role)
        assertEquals(MessageRole.ASSISTANT, cleaned[1].role)
    }

    @Test
    fun `plain conversation is untouched`() {
        val messages = listOf(
            msg(MessageRole.USER, "hi"),
            msg(MessageRole.ASSISTANT, "hello"),
            msg(MessageRole.USER, "bye"),
        )
        val cleaned = ConversationRepository.sanitizeToolPairing(messages)
        assertEquals(3, cleaned.size)
    }

    @Test
    fun `multiple sequential tool rounds all kept when complete`() {
        val messages = listOf(
            msg(MessageRole.USER, "task"),
            msg(MessageRole.ASSISTANT, "", listOf(LlmToolCall("c1", "list_dir", "{}"))),
            msg(MessageRole.TOOL, "r1", toolCallId = "c1"),
            msg(MessageRole.ASSISTANT, "", listOf(LlmToolCall("c2", "run_shell", "{}"))),
            msg(MessageRole.TOOL, "r2", toolCallId = "c2"),
            msg(MessageRole.ASSISTANT, "完成"),
        )
        val cleaned = ConversationRepository.sanitizeToolPairing(messages)
        assertEquals(6, cleaned.size)
    }

    @Test
    fun `later complete round kept when earlier round broken`() {
        val messages = listOf(
            msg(MessageRole.USER, "task"),
            msg(MessageRole.ASSISTANT, "", listOf(LlmToolCall("c1", "list_dir", "{}"))), // 缺结果
            msg(MessageRole.USER, "再试一次"),
            msg(MessageRole.ASSISTANT, "", listOf(LlmToolCall("c2", "run_shell", "{}"))),
            msg(MessageRole.TOOL, "r2", toolCallId = "c2"),
            msg(MessageRole.ASSISTANT, "好了"),
        )
        val cleaned = ConversationRepository.sanitizeToolPairing(messages)
        // USER task / USER 再试一次 / ASSISTANT(c2) / TOOL(r2) / ASSISTANT 好了
        assertEquals(5, cleaned.size)
        assertEquals("再试一次", cleaned[1].content)
    }

    @Test
    fun `screenshots and local notices do not break a completed tool batch`() {
        val user = msg(MessageRole.USER, "操作手机")
        val call = msg(MessageRole.ASSISTANT, "", listOf(
            LlmToolCall("c1", "screenshot", "{}"),
            LlmToolCall("c2", "tap", "{}"),
        ))
        val screenshot = msg(MessageRole.ASSISTANT).copy(
            attachmentsJson = MessageAttachments.encode(listOf("/data/user/0/kai/shot.png"), emptyList()),
            thinking = "当前屏幕",
        )
        val first = msg(MessageRole.TOOL, "shot saved", toolCallId = "c1")
        val notice = msg(MessageRole.NOTICE, "正在继续")
        val error = msg(MessageRole.ERROR, "本地提示")
        val second = msg(MessageRole.TOOL, "tapped", toolCallId = "c2")
        val done = msg(MessageRole.ASSISTANT, "完成")

        val cleaned = ConversationRepository.sanitizeToolPairing(
            listOf(user, call, screenshot, first, notice, error, second, done),
        )
        assertEquals(listOf(user, call, first, second, screenshot, notice, error, done), cleaned)
        assertEquals(cleaned, ConversationRepository.sanitizeToolPairing(cleaned))
    }

    @Test
    fun `local evidence survives an incomplete tool batch`() {
        val user = msg(MessageRole.USER, "task")
        val call = msg(MessageRole.ASSISTANT, "", listOf(
            LlmToolCall("c1", "screenshot", "{}"),
            LlmToolCall("c2", "tap", "{}"),
        ))
        val screenshot = msg(MessageRole.ASSISTANT).copy(
            attachmentsJson = MessageAttachments.encode(listOf("/sdcard/shot.png"), emptyList()),
        )
        val notice = msg(MessageRole.NOTICE, "stopped")
        val error = msg(MessageRole.ERROR, "network lost")
        val first = msg(MessageRole.TOOL, "shot saved", toolCallId = "c1")

        assertEquals(
            listOf(user, screenshot, notice, error),
            ConversationRepository.sanitizeToolPairing(listOf(user, call, screenshot, notice, first, error)),
        )
    }

    @Test
    fun `a user message remains a hard boundary for pairing`() {
        val call = msg(MessageRole.ASSISTANT, "", listOf(LlmToolCall("c1", "tap", "{}")))
        val notice = msg(MessageRole.NOTICE, "local")
        val user = msg(MessageRole.USER, "新要求")
        val orphan = msg(MessageRole.TOOL, "late result", toolCallId = "c1")
        val answer = msg(MessageRole.ASSISTANT, "收到")

        assertEquals(
            listOf(notice, user, answer),
            ConversationRepository.sanitizeToolPairing(listOf(call, notice, user, orphan, answer)),
        )
    }

    @Test
    fun `assistant text with an image remains a hard boundary for pairing`() {
        val call = msg(MessageRole.ASSISTANT, "", listOf(LlmToolCall("c1", "tap", "{}")))
        val textWithImage = msg(MessageRole.ASSISTANT, "这是一条正常回复").copy(
            attachmentsJson = MessageAttachments.encode(listOf("/sdcard/shot.png"), emptyList()),
        )
        val orphan = msg(MessageRole.TOOL, "late result", toolCallId = "c1")

        assertEquals(
            listOf(textWithImage),
            ConversationRepository.sanitizeToolPairing(listOf(call, textWithImage, orphan)),
        )
    }

    @Test
    fun `file attachments are not mistaken for screenshot-only messages`() {
        val call = msg(MessageRole.ASSISTANT, "", listOf(LlmToolCall("c1", "tap", "{}")))
        val fileMessage = msg(MessageRole.ASSISTANT).copy(
            attachmentsJson = MessageAttachments.encode(emptyList(), listOf(FileAttachment("report.txt"))),
        )
        val orphan = msg(MessageRole.TOOL, "late result", toolCallId = "c1")

        assertEquals(
            listOf(fileMessage),
            ConversationRepository.sanitizeToolPairing(listOf(call, fileMessage, orphan)),
        )
    }

    @Test
    fun `results follow their call order with duplicates and unrelated results discarded`() {
        val call = msg(MessageRole.ASSISTANT, "", listOf(
            LlmToolCall("c1", "tap", "{}"),
            LlmToolCall("c2", "screenshot", "{}"),
        ))
        val second = msg(MessageRole.TOOL, "shot saved", toolCallId = "c2")
        val first = msg(MessageRole.TOOL, "tapped", toolCallId = "c1")
        val duplicate = msg(MessageRole.TOOL, "cancelled after completion", toolCallId = "c1")
        val unrelated = msg(MessageRole.TOOL, "orphan", toolCallId = "other")

        assertEquals(
            listOf(call, first, second),
            ConversationRepository.sanitizeToolPairing(listOf(call, second, first, duplicate, unrelated)),
        )
    }
}
