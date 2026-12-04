package com.mobileagent.agent.artifacts

import com.mobileagent.agent.workspace.WorkspaceChangedFile
import com.mobileagent.agent.workspace.WorkspaceChanges
import com.mobileagent.agent.workspace.WorkspaceChangesSummary
import com.mobileagent.data.sessionlog.SessionEventLog
import com.mobileagent.data.sessionlog.SessionEventRecorder
import com.mobileagent.tools.DeliverablesStore
import com.mobileagent.tools.PresentedFile
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 轮末卡片读取路径测试（P0.3）：真实 [SessionEventLog] + [SessionEventRecorder] 临时目录。
 *
 * 验证三件事（对应设计里的三条承诺）：
 * ① 事件落盘后能读回（App 重启后仍可见）；
 * ② 内存 store 优先（本轮刚结束、记录器还没落盘也能立刻显示），且优先于旧事件；
 * ③ 记录器不可用/什么都没有时安全返回 null，绝不抛。
 */
class TurnArtifactsRepositoryTest {

    private val conversationId = 910_001L
    private val otherConversationId = 910_002L

    private lateinit var dir: File
    private lateinit var log: SessionEventLog
    private lateinit var recorder: SessionEventRecorder
    private lateinit var repository: TurnArtifactsRepository

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("kai-turn-artifacts").toFile()
        log = SessionEventLog(dir)
        recorder = SessionEventRecorder(log)
        repository = TurnArtifactsRepository(recorder)
        // 全局内存 store 是应用级单例：先清掉可能残留的数据，测试之间不互相污染。
        clearMemoryStores()
    }

    @After
    fun tearDown() {
        recorder.close()
        dir.deleteRecursively()
        clearMemoryStores()
    }

    @Test
    fun `reads the latest turn from the session event log after flush`() = runBlocking {
        val summary = summary(added = 11, deleted = 3, files = listOf("a.kt", "b.kt"))
        val presented = listOf(PresentedFile("/sdcard/Download/ws/out.apk", "可安装的包"))
        recorder.record(
            conversationId,
            TurnArtifactsCodec.EVENT_TYPE,
            TurnArtifactsCodec.encode(summary, presented),
        )
        assertTrue(recorder.flush())

        val artifacts = requireNotNull(repository.latest(conversationId)) {
            "事件落盘后必须能读回（重启可见）"
        }
        assertEquals(11L, artifacts.added)
        assertEquals(3L, artifacts.deleted)
        assertEquals(2, artifacts.files.size)
        assertEquals("a.kt", artifacts.files[0].path)
        assertEquals(1, artifacts.presented.size)
        assertEquals("可安装的包", artifacts.presented[0].description)
        assertEquals("/sdcard/Download/ws", artifacts.cwd)
    }

    @Test
    fun `memory store wins so a just-finished turn shows before the log is flushed`() = runBlocking {
        // 只写内存（模拟"收尾已写 store、事件还在异步队列里"），不写任何事件。
        WorkspaceChanges.putLatest(conversationId, summary(added = 4, deleted = 1, files = listOf("only-memory.kt")))
        DeliverablesStore.register(
            conversationId,
            listOf(PresentedFile("/sdcard/Download/ws/内存交付.txt", "内存里的说明")),
        )

        val artifacts = requireNotNull(repository.latest(conversationId)) {
            "内存 store 有数据时必须立刻返回（不能等事件落盘）"
        }
        assertEquals(4L, artifacts.added)
        assertEquals(1L, artifacts.deleted)
        assertEquals(listOf("only-memory.kt"), artifacts.files.map { it.path })
        assertEquals(1, artifacts.presented.size)
        assertEquals("内存里的说明", artifacts.presented[0].description)
    }

    @Test
    fun `memory store takes priority over an older event`() = runBlocking {
        // 上一轮已落盘（added=100），本轮内存里是新的（added=2）：必须读内存。
        recorder.record(
            conversationId,
            TurnArtifactsCodec.EVENT_TYPE,
            TurnArtifactsCodec.encode(summary(added = 100, deleted = 0, files = listOf("old.kt")), emptyList()),
        )
        assertTrue(recorder.flush())
        WorkspaceChanges.putLatest(conversationId, summary(added = 2, deleted = 0, files = listOf("new.kt")))

        val artifacts = requireNotNull(repository.latest(conversationId))
        assertEquals("内存优先：上一轮的旧事件不能覆盖本轮", 2L, artifacts.added)
        assertEquals(listOf("new.kt"), artifacts.files.map { it.path })
    }

    @Test
    fun `per-conversation isolation keeps other sessions artifacts out`() = runBlocking {
        WorkspaceChanges.putLatest(conversationId, summary(added = 5, deleted = 0, files = listOf("mine.kt")))

        assertNull("别的会话没有产物时不能串台", repository.latest(otherConversationId))
        assertNotNull(repository.latest(conversationId))
    }

    @Test
    fun `empty turn event suppresses the previous turn card after restart`() = runBlocking {
        // 上一轮有产物；本轮什么都没交付/没改动（收尾总是写一条空事件）。
        recorder.record(
            conversationId,
            TurnArtifactsCodec.EVENT_TYPE,
            TurnArtifactsCodec.encode(summary(added = 999, deleted = 0, files = listOf("stale.kt")), emptyList()),
        )
        recorder.record(
            conversationId,
            TurnArtifactsCodec.EVENT_TYPE,
            TurnArtifactsCodec.encode(null, emptyList()),
        )
        assertTrue(recorder.flush())

        val artifacts = requireNotNull(repository.latest(conversationId)) {
            "最近一轮是空产物也应有明确结果（用于压掉旧卡）"
        }
        assertTrue("本轮无产物 → isEmpty，界面不显示过期卡片", artifacts.isEmpty)
    }

    @Test
    fun `disabled recorder returns null instead of throwing`() = runBlocking {
        val disabledRepo = TurnArtifactsRepository(SessionEventRecorder.disabled())
        assertNull(disabledRepo.latest(conversationId))
        assertNull(disabledRepo.latest(otherConversationId))
    }

    // ---------- 辅助 ----------

    private fun summary(
        added: Long,
        deleted: Long,
        files: List<String>,
    ) = WorkspaceChangesSummary(
        turn = 1,
        cwd = "/sdcard/Download/ws",
        files = files.map { WorkspaceChangedFile(it, it, added = added, deleted = deleted) },
        total = files.size,
        added = added,
        deleted = deleted,
    )

    private fun clearMemoryStores() {
        DeliverablesStore.clearAll()
        WorkspaceChanges.clearLatest(conversationId)
        WorkspaceChanges.clearLatest(otherConversationId)
    }
}
