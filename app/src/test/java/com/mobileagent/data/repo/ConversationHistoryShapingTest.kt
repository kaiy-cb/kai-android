package com.mobileagent.data.repo

import android.app.Application
import android.content.Context
import androidx.room.Room
import com.mobileagent.data.db.AgentDatabase
import com.mobileagent.data.db.ConversationEntity
import com.mobileagent.data.db.MessageEntity
import com.mobileagent.data.db.MessageRole
import com.mobileagent.data.sessionlog.SessionEventLog
import com.mobileagent.data.sessionlog.SessionEventRecorder
import com.mobileagent.data.sessionlog.SessionEventType
import com.mobileagent.llm.LlmToolCall
import com.mobileagent.llm.Role
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * P0.2（2026-11-07）：`ConversationRepository.toLlmMessages` 的"送模型前瘦身"接线测试。
 *
 * 为什么用 Robolectric + in-memory Room + **真实** ConversationRepository（不 mock 仓储）：
 * 本仓库出过"单测全绿但生产没接线"的先例（S11）。这里走真实入口
 * `repository.toLlmMessages(...)`——删掉 ToolResultPruner / ImageOffload 的接线，
 * 下面这些断言必须变红。
 *
 * 同时锁住两条纪律：
 * 1. **DB 内容绝不改**：剪枝/省略只影响这一次请求的历史，Room 仍是证据与回放源；
 * 2. **最近消息受保护**：当前活跃步骤的工具输出、用户刚发的图不能被省掉。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28], manifest = Config.NONE)
class ConversationHistoryShapingTest {

    private lateinit var context: Context
    private lateinit var db: AgentDatabase
    private lateinit var repository: ConversationRepository
    private val json = Json { ignoreUnknownKeys = true }
    private val toolCallSerializer = ListSerializer(LlmToolCall.serializer())
    private var eventLogDir: File? = null

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, AgentDatabase::class.java).build()
        repository = newRepository()
    }

    @After
    fun tearDown() {
        db.close()
        eventLogDir?.deleteRecursively()
    }

    /** 文档/设计里写死的预算参数：测试直接引用实现常量，防止两边魔数悄悄漂移。 */
    @Test
    fun shapingBudgetsMatchDocumentedDesign() {
        assertEquals(8_000, HISTORY_TOOL_RESULT_BUDGET_CHARS)
        assertEquals(8, HISTORY_KEEP_RECENT_MESSAGES)
        assertEquals(4, HISTORY_MAX_IMAGES)
        assertEquals(3, HISTORY_IMAGE_KEEP_LAST_MESSAGES)
    }

    // ---------- 工具结果剪枝 ----------

    @Test
    fun oldOversizedToolResultIsPrunedForModelButDbKeepsFullContent() = runBlocking {
        assertEquals("样本必须是 30,000 字符的超预算工具输出", 30_000, LONG_TOOL_OUTPUT.length)
        val conversationId = createConversation()
        insertMessage(conversationId, MessageRole.USER, "run the long command")
        insertAssistantWithToolCall(conversationId, callId = "call-1", toolName = "run_shell")
        val toolMessageId = insertMessage(
            conversationId = conversationId,
            role = MessageRole.TOOL,
            content = LONG_TOOL_OUTPUT,
            toolCallId = "call-1",
            toolName = "run_shell",
        )
        // 再追加 12 条消息：工具结果被推到「最近 8 条」之外，才允许剪枝。
        repeat(12) { insertMessage(conversationId, MessageRole.USER, "follow-up $it") }

        val history = repository.toLlmMessages(conversationId, contextWindow = 0)

        val tool = history.messages.single { it.role == Role.TOOL }
        assertNotNull(tool.content)
        assertTrue("超预算工具结果应被剪短", tool.content!!.length < LONG_TOOL_OUTPUT.length)
        assertTrue(
            "剪枝后要带可识别标记，模型才知道中间被省略",
            tool.content!!.contains("[tool result pruned"),
        )
        assertEquals(1, history.prunedToolResults)
        assertTrue("要统计减少的码点数", history.prunedChars > 0)
        assertEquals(0, history.offloadedImages)

        // DB 内容绝不改：剪枝只影响"这次请求的历史"。
        val stored = db.messageDao().list(conversationId).single { it.id == toolMessageId }
        assertEquals(LONG_TOOL_OUTPUT.length, stored.content.length)
        assertEquals(LONG_TOOL_OUTPUT, stored.content)
    }

    @Test
    fun oversizedToolResultInsideRecentMessagesIsSentInFull() = runBlocking {
        val conversationId = createConversation()
        insertMessage(conversationId, MessageRole.USER, "run the long command")
        insertAssistantWithToolCall(conversationId, callId = "call-1", toolName = "run_shell")
        val toolMessageId = insertMessage(
            conversationId = conversationId,
            role = MessageRole.TOOL,
            content = LONG_TOOL_OUTPUT,
            toolCallId = "call-1",
            toolName = "run_shell",
        )
        // 总共正好 8 条：工具结果仍在"最近 8 条"保护区内（当前活跃步骤必须完整）。
        repeat(5) { insertMessage(conversationId, MessageRole.USER, "follow-up $it") }

        val history = repository.toLlmMessages(conversationId, contextWindow = 0)

        val tool = history.messages.single { it.role == Role.TOOL }
        assertEquals("最近消息里的工具结果不能剪", LONG_TOOL_OUTPUT, tool.content)
        assertEquals(0, history.prunedToolResults)
        assertEquals(0, history.prunedChars)
        assertEquals(
            LONG_TOOL_OUTPUT,
            db.messageDao().list(conversationId).single { it.id == toolMessageId }.content,
        )
    }

    // ---------- 历史图片省略 ----------

    @Test
    fun oldestHistoryImagesAreOffloadedForModelButDbAttachmentsStay() = runBlocking {
        val conversationId = createConversation()
        val imageMessageIds = ArrayList<Long>()
        repeat(6) { index ->
            imageMessageIds += insertImageMessage(conversationId, "look at screenshot $index")
            // 穿插纯文本消息，模拟真实长会话（图片引用仍按时间顺序收集）。
            insertMessage(conversationId, MessageRole.USER, "note $index")
        }

        val history = repository.toLlmMessages(conversationId, contextWindow = 0)

        // 6 张图 > 预算 4 张；最近 3 条带图消息受保护 → 省略最旧的 2 张，保留较新的旧图 1 张 + 最近 3 张。
        assertEquals(2, history.offloadedImages)
        val userMessages = history.messages.filter { it.role == Role.USER }
        for (index in 0..1) {
            val dropped = userMessages.single { it.content == "look at screenshot $index" }
            assertEquals("最旧的图要被省略", emptyList<String>(), dropped.imagesBase64)
        }
        for (index in 2..5) {
            val kept = userMessages.single { it.content == "look at screenshot $index" }
            assertEquals("预算内/最近消息的图片要保留", listOf(IMAGE), kept.imagesBase64)
        }

        // DB 附件仍完整：省略动作只发生在"送模型"这一侧。
        val storedAttachments = db.messageDao().list(conversationId)
            .filter { it.id in imageMessageIds }
            .map { MessageAttachments.parseImages(it.attachmentsJson) }
        assertEquals(6, storedAttachments.size)
        assertTrue("DB 附件不能被省略动作改写", storedAttachments.all { it == listOf(IMAGE) })
    }

    // ---------- 无副作用 ----------

    @Test
    fun shortHistoryHasNoShapingSideEffects() = runBlocking {
        val conversationId = createConversation()
        insertMessage(conversationId, MessageRole.USER, "hi")
        insertAssistantWithToolCall(conversationId, callId = "call-1", toolName = "list_dir")
        insertMessage(
            conversationId = conversationId,
            role = MessageRole.TOOL,
            content = "a.txt b.txt",
            toolCallId = "call-1",
            toolName = "list_dir",
        )
        insertImageMessage(conversationId, "only screenshot")

        val history = repository.toLlmMessages(conversationId, contextWindow = 0)

        assertEquals(0, history.prunedToolResults)
        assertEquals(0, history.prunedChars)
        assertEquals(0, history.offloadedImages)
        val images = history.messages.filter { it.role == Role.USER }.flatMap { it.imagesBase64 }
        assertEquals(listOf(IMAGE), images)
    }

    // ---------- 会话事件（按签名去重） ----------

    @Test
    fun historyPrunedEventRecordsOncePerSignatureAndAgainAfterSignatureChanges() = runBlocking {
        // 去重表是进程内静态 Map（按 conversationId）：用显式唯一 id，避免与其他用例（id=1）串味。
        val conversationId = 7_000_000_000L + (UUID.randomUUID().leastSignificantBits and 0xFFFF_FFFFL)
        db.conversationDao().insert(
            ConversationEntity(id = conversationId, title = "history pruned log", createdAt = 1L, updatedAt = 2L),
        )
        val dir = File(context.filesDir, "session-events-history-${UUID.randomUUID()}")
        eventLogDir = dir
        val log = SessionEventLog(dir)
        val recorder = SessionEventRecorder(log)
        val loggedRepository = ConversationRepository(
            db,
            json,
            DefaultModelKeyProvider { "deepseek::deepseek-flash" },
            DefaultAgentLevelProvider { "standard" },
            recorder,
        )

        try {
            insertMessage(conversationId, MessageRole.USER, "run the long command")
            insertAssistantWithToolCall(conversationId, callId = "call-1", toolName = "run_shell")
            insertMessage(
                conversationId = conversationId,
                role = MessageRole.TOOL,
                content = LONG_TOOL_OUTPUT,
                toolCallId = "call-1",
                toolName = "run_shell",
            )
            repeat(12) { insertMessage(conversationId, MessageRole.USER, "follow-up $it") }

            val first = loggedRepository.toLlmMessages(conversationId, contextWindow = 0)
            assertEquals(1, first.prunedToolResults)
            // 每步 rebuild 都会重新装配同一段历史：同签名不能刷第二条事件。
            val second = loggedRepository.toLlmMessages(conversationId, contextWindow = 0)
            assertEquals(1, second.prunedToolResults)
            assertTrue(recorder.flush())

            var events = log.read(conversationId).events
                .filter { it.type == SessionEventType.HISTORY_PRUNED }
            assertEquals("同会话同签名只记一条", 1, events.size)
            val payload = events.single().payload
            assertEquals(1, payload["prunedToolResults"]!!.jsonPrimitive.content.toInt())
            assertTrue(payload["prunedChars"]!!.jsonPrimitive.content.toInt() > 0)
            assertEquals(0, payload["offloadedImages"]!!.jsonPrimitive.content.toInt())
            assertEquals("1:${first.prunedChars}:0", payload["signature"]!!.jsonPrimitive.content)

            // 历史继续变长、又出现一条超预算工具结果 → 签名变化，必须再记一条（不是"只记第一次"）。
            insertAssistantWithToolCall(conversationId, callId = "call-2", toolName = "fetch_logs")
            insertMessage(
                conversationId = conversationId,
                role = MessageRole.TOOL,
                content = LONG_TOOL_OUTPUT.reversed(),
                toolCallId = "call-2",
                toolName = "fetch_logs",
            )
            repeat(10) { insertMessage(conversationId, MessageRole.USER, "after $it") }

            val third = loggedRepository.toLlmMessages(conversationId, contextWindow = 0)
            assertEquals(2, third.prunedToolResults)
            assertTrue(recorder.flush())

            events = log.read(conversationId).events
                .filter { it.type == SessionEventType.HISTORY_PRUNED }
            assertEquals("签名变化要再记一条", 2, events.size)
            assertEquals(2, events.last().payload["prunedToolResults"]!!.jsonPrimitive.content.toInt())
        } finally {
            recorder.close()
        }
    }

    // ---------- helpers ----------

    private fun newRepository(): ConversationRepository =
        ConversationRepository(
            db,
            json,
            DefaultModelKeyProvider { "deepseek::deepseek-flash" },
            DefaultAgentLevelProvider { "standard" },
        )

    private suspend fun createConversation(title: String = ConversationRepository.DEFAULT_TITLE): Long =
        db.conversationDao().insert(ConversationEntity(title = title, createdAt = 1L, updatedAt = 2L))

    /**
     * 插入一条消息（role/createdAt 必填）。
     *
     * tool 消息的 [toolCallId] 必须与 assistant 的 toolCallsJson 配对，否则
     * [ConversationRepository.sanitizeToolPairing] 会把整组丢掉——那就测不到剪枝了。
     */
    private suspend fun insertMessage(
        conversationId: Long,
        role: String,
        content: String,
        toolCallsJson: String? = null,
        toolCallId: String? = null,
        toolName: String? = null,
        attachmentsJson: String? = null,
    ): Long = db.messageDao().insert(
        MessageEntity(
            conversationId = conversationId,
            role = role,
            content = content,
            toolCallsJson = toolCallsJson,
            toolCallId = toolCallId,
            toolName = toolName,
            attachmentsJson = attachmentsJson,
            createdAt = System.currentTimeMillis(),
        ),
    )

    private suspend fun insertAssistantWithToolCall(
        conversationId: Long,
        callId: String,
        toolName: String,
    ): Long = insertMessage(
        conversationId = conversationId,
        role = MessageRole.ASSISTANT,
        content = "calling $toolName",
        toolCallsJson = json.encodeToString(
            toolCallSerializer,
            listOf(LlmToolCall(id = callId, name = toolName, arguments = "{}")),
        ),
    )

    private suspend fun insertImageMessage(conversationId: Long, text: String): Long =
        insertMessage(
            conversationId = conversationId,
            role = MessageRole.USER,
            content = text,
            attachmentsJson = MessageAttachments.encode(listOf(IMAGE), emptyList()),
        )

    private companion object {
        /** 与 QueuedHandoffTransactionTest 同一张合法 1x1 PNG（MessageAttachments 的 base64 形态校验会认它）。 */
        const val IMAGE =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="

        /** 30,000 字符——远超 ToolResultPruner.DEFAULT_BUDGET_CHARS（8,000 码点）的预算。 */
        val LONG_TOOL_OUTPUT: String = buildString {
            repeat(2_000) { append("line-0123456789") }
        }
    }
}
