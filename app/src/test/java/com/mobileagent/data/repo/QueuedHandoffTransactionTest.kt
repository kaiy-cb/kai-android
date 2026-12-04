package com.mobileagent.data.repo

import android.app.Application
import android.content.Context
import androidx.room.Room
import com.mobileagent.data.db.AgentDatabase
import com.mobileagent.data.db.ConversationEntity
import com.mobileagent.data.db.MessageRole
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Exercises the production repository and Room/SQLite transaction, not a fake store. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28], manifest = Config.NONE)
class QueuedHandoffTransactionTest {
    private lateinit var context: Context
    private lateinit var db: AgentDatabase
    private lateinit var repository: ConversationRepository
    private var diskDatabaseName: String? = null
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, AgentDatabase::class.java).build()
        repository = newRepository()
    }

    @After
    fun tearDown() {
        db.close()
        diskDatabaseName?.let { context.deleteDatabase(it) }
    }

    @Test
    fun acceptingOneOfTwoIdenticalItemsPreservesAttachmentsAndOtherConversations() = runBlocking {
        val conversationId = createConversation()
        val otherId = createConversation("other")
        val selected = queuedItem()
        val identical = selected.copy()
        val tail = QueuedItem("later")
        repository.saveQueued(conversationId, listOf(selected, identical, tail))
        repository.saveQueued(otherId, listOf(selected))
        val otherQueueBefore = db.queuedMessageDao().list(otherId)
        val otherConversationBefore = db.conversationDao().getById(otherId)

        val messageId = repository.acceptQueued(conversationId, selected, listOf(identical, tail))

        val message = db.messageDao().list(conversationId).single()
        assertEquals(messageId, message.id)
        assertEquals(MessageRole.USER, message.role)
        assertEquals(selected.text, message.content)
        assertEquals(selected.images, MessageAttachments.parseImages(message.attachmentsJson))
        assertEquals(selected.files, MessageAttachments.parseFiles(message.attachmentsJson))
        assertEquals(listOf(identical, tail), repository.listQueued(conversationId))
        assertEquals(otherQueueBefore, db.queuedMessageDao().list(otherId))
        assertEquals(otherConversationBefore, db.conversationDao().getById(otherId))
        assertTrue(db.messageDao().list(otherId).isEmpty())
    }

    @Test
    fun rejectedUserInsertKeepsTheQueueAndConversationUnchanged() = runBlocking {
        assertHandoffRollsBack("messages", "INSERT", "NEW")
    }

    @Test
    fun rejectedQueueDeleteRollsBackTheInsertedUserAndConversationMetadata() = runBlocking {
        assertHandoffRollsBack("queued_messages", "DELETE", "OLD")
    }

    @Test
    fun committedHandoffSurvivesDatabaseReopenWithOneUserMessage() = runBlocking {
        db.close()
        val name = "queued-handoff-${UUID.randomUUID()}.db"
        diskDatabaseName = name
        db = Room.databaseBuilder(context, AgentDatabase::class.java, name).build()
        repository = newRepository()
        val conversationId = createConversation()
        val selected = queuedItem()
        repository.saveQueued(conversationId, listOf(selected))

        val acceptedId = repository.acceptQueued(conversationId, selected, emptyList())
        assertTrue(context.getDatabasePath(name).isFile)
        db.close()
        db = Room.databaseBuilder(context, AgentDatabase::class.java, name).build()
        repository = newRepository()

        assertTrue(repository.listQueued(conversationId).isEmpty())
        val message = db.messageDao().list(conversationId).single()
        assertEquals(acceptedId, message.id)
        assertEquals(MessageRole.USER, message.role)
        assertEquals(selected.text, message.content)
        assertEquals(selected.images, MessageAttachments.parseImages(message.attachmentsJson))
        assertEquals(selected.files, MessageAttachments.parseFiles(message.attachmentsJson))
    }

    private suspend fun assertHandoffRollsBack(table: String, operation: String, row: String) {
        val conversationId = createConversation()
        val selected = queuedItem()
        val remaining = listOf(QueuedItem("keep queued"))
        repository.saveQueued(conversationId, listOf(selected) + remaining)
        val originalQueue = db.queuedMessageDao().list(conversationId)
        val originalMessages = db.messageDao().list(conversationId)
        val originalConversation = db.conversationDao().getById(conversationId)
        // SQLite ABORT rolls back only the failing statement. The repository's real
        // withTransaction must undo earlier writes as well (including title/touch).
        db.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER reject_handoff
            BEFORE $operation ON $table
            WHEN $row.conversationId = $conversationId
            BEGIN
                SELECT RAISE(ABORT, 'injected handoff failure');
            END
            """.trimIndent(),
        )

        var failure: Exception? = null
        try {
            repository.acceptQueued(conversationId, selected, remaining)
        } catch (caught: Exception) {
            failure = caught
        }

        assertNotNull("The SQLite trigger must reject the actual repository write", failure)
        assertTrue(failure.toString().contains("injected handoff failure"))
        assertEquals(originalQueue, db.queuedMessageDao().list(conversationId))
        assertEquals(originalMessages, db.messageDao().list(conversationId))
        assertEquals(originalConversation, db.conversationDao().getById(conversationId))
    }

    private fun newRepository(): ConversationRepository =
        ConversationRepository(
            db,
            json,
            DefaultModelKeyProvider { "deepseek::deepseek-flash" },
            DefaultAgentLevelProvider { "standard" },
        )

    /** 回归（2026-10-19 真机 bug）：从会话列表新建的话题曾漏写 modelOverride。 */
    @Test
    fun newConversationCapturesTheDefaultModelAtCreationTime() = runBlocking {
        val id = repository.createConversation()

        assertEquals("deepseek::deepseek-flash", repository.getConversation(id)?.modelOverride)
    }

    /** 用户要求：每个话题各自记住执行深度；新话题创建时继承当时的全局默认。 */
    @Test
    fun newConversationCapturesTheDefaultAgentLevelAtCreationTime() = runBlocking {
        repository = ConversationRepository(
            db,
            json,
            DefaultModelKeyProvider { "deepseek::deepseek-flash" },
            DefaultAgentLevelProvider { "expert" },
        )

        val id = repository.createConversation()

        assertEquals("expert", repository.getConversation(id)?.agentLevel)
        // 话题级写入只影响自己：另一个话题保持自己的值
        repository.setAgentLevel(id, "standard")
        assertEquals("standard", repository.getConversation(id)?.agentLevel)
    }

    /** 设置读失败不能把"新建会话"一起拖垮（留空，打开话题时会补写）。 */
    @Test
    fun conversationCreationSurvivesDefaultModelLookupFailure() = runBlocking {
        repository = ConversationRepository(
            db,
            json,
            DefaultModelKeyProvider { error("settings unavailable") },
            DefaultAgentLevelProvider { error("settings unavailable") },
        )

        val id = repository.createConversation()

        assertNull(repository.getConversation(id)?.modelOverride)
        assertNull(repository.getConversation(id)?.agentLevel)
    }

    private suspend fun createConversation(title: String = ConversationRepository.DEFAULT_TITLE): Long =
        db.conversationDao().insert(ConversationEntity(title = title, createdAt = 1L, updatedAt = 2L))

    private fun queuedItem() = QueuedItem(
        text = "same request",
        images = listOf(IMAGE),
        files = listOf(FileAttachment("note.txt", "/sdcard/note.txt", 5L, "hello")),
    )

    private companion object {
        const val IMAGE = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
    }
}
