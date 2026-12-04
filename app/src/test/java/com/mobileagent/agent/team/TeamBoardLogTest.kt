package com.mobileagent.agent.team

import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 任务板追加日志测试（钉住 [TeamBoardLog] 的持久化契约）：
 * header 版本化、seq 单调（含并发）、重启后回放最后快照、半截行容忍与修复、
 * 版本/格式不兼容只读不写、坏行/未知事件类型的前后兼容。
 *
 * 全部用临时目录 + 真实文件（不用 mock）：日志层最容易错的正是文件边界。
 */
class TeamBoardLogTest {

    private val dirs = ArrayList<File>()

    @After
    fun tearDown() {
        dirs.forEach { runCatching { it.deleteRecursively() } }
    }

    private fun newDir(): File = Files.createTempDirectory("kai-team-board-").toFile().also { dirs += it }

    private fun task(
        id: Int,
        revision: Int = 1,
        status: SharedTaskStatus = SharedTaskStatus.PENDING,
        owner: String? = null,
    ): SharedTask = SharedTask(
        id = id,
        revision = revision,
        subject = "任务$id",
        status = status,
        owner = owner,
    )

    private fun mail(id: Int, to: String? = null, text: String = "开工"): TeamMail =
        TeamMail(id = id, from = "lead", to = to, text = text, at = 1_700_000_000_000L)

    private val rawJson = Json { ignoreUnknownKeys = true }

    private fun rawLines(file: File): List<String> = file.readLines(Charsets.UTF_8)

    private fun eventLines(file: File): List<TeamBoardEvent> =
        rawLines(file).drop(1).filter { it.isNotBlank() }
            .map { rawJson.decodeFromString(TeamBoardEvent.serializer(), it) }

    // ---------- 基本 roundtrip / 文件形态 ----------

    @Test
    fun `append and read roundtrip tasks and mails`() {
        val log = TeamBoardLog(newDir())
        assertTrue(log.appendTask(7, task(1), created = true))
        assertTrue(
            log.appendTask(
                7,
                task(1, revision = 2, status = SharedTaskStatus.IN_PROGRESS, owner = "worker-a"),
                created = false,
            ),
        )
        assertTrue(log.appendMail(7, mail(1)))

        val read = log.read(7)
        assertFalse(read.incompatible)
        assertFalse(read.trailingPartialDropped)
        assertEquals(1, read.tasks.size)
        assertEquals(2, read.tasks[0].revision)
        assertEquals(SharedTaskStatus.IN_PROGRESS, read.tasks[0].status)
        assertEquals("worker-a", read.tasks[0].owner)
        assertEquals(1, read.mails.size)
        assertEquals("lead", read.mails[0].from)
        assertEquals("开工", read.mails[0].text)
        assertEquals(1_700_000_000_000L, read.mails[0].at)
    }

    @Test
    fun `file layout and header are versioned`() {
        val log = TeamBoardLog(newDir())
        assertEquals("team-7.jsonl", log.fileFor(7).name)
        assertTrue(log.appendTask(7, task(1), created = true))
        assertTrue(log.appendMail(7, mail(1)))

        val lines = rawLines(log.fileFor(7))
        assertEquals(3, lines.size) // header + 2 事件

        val header = rawJson.decodeFromString(TeamBoardHeader.serializer(), lines[0])
        assertEquals(TEAM_BOARD_FORMAT, header.format)
        assertEquals(TEAM_BOARD_VERSION, header.version)
        assertEquals(7L, header.conversationId)

        val events = eventLines(log.fileFor(7))
        assertEquals(listOf(TeamBoardEventType.TASK_CREATED, TeamBoardEventType.MAIL_SENT), events.map { it.type })
        assertEquals(listOf(1L, 2L), events.map { it.seq })
        assertEquals(TEAM_BOARD_VERSION, events[0].version)
        assertEquals("task", events[0].payload.keys.single())
        assertEquals("mail", events[1].payload.keys.single())
    }

    @Test
    fun `new instance replays the board after restart`() {
        val dir = newDir()
        val first = TeamBoardLog(dir)
        assertTrue(first.appendTask(3, task(1), created = true))
        assertTrue(first.appendTask(3, task(2, status = SharedTaskStatus.COMPLETED), created = true))
        assertTrue(first.appendMail(3, mail(1)))

        // 新实例 = 进程重启：seq/任务板都必须从文件恢复
        val second = TeamBoardLog(dir, clock = { 42L })
        val read = second.read(3)
        assertFalse(read.incompatible)
        assertEquals(listOf(1, 2), read.tasks.map { it.id })
        assertEquals(1, read.mails.size)
        assertTrue(second.appendTask(3, task(1, revision = 2), created = false))
        // 重启前 3 条事件（seq 1..3），重启后新实例从文件末尾恢复，继续 seq 4
        assertEquals(listOf(1L, 2L, 3L, 4L), eventLines(second.fileFor(3)).map { it.seq })
    }

    @Test
    fun `read returns tasks sorted by id and last snapshot wins`() {
        val log = TeamBoardLog(newDir())
        assertTrue(log.appendTask(1, task(3), created = true))
        assertTrue(log.appendTask(1, task(1), created = true))
        assertTrue(log.appendTask(1, task(2), created = true))
        assertEquals(listOf(1, 2, 3), log.read(1).tasks.map { it.id })

        // 同一任务的多条快照：回放取最后一条（完整快照，不是增量）
        assertTrue(log.appendTask(1, task(3, revision = 2, status = SharedTaskStatus.IN_PROGRESS, owner = "w"), created = false))
        assertTrue(log.appendTask(1, task(3, revision = 3, status = SharedTaskStatus.COMPLETED, owner = "w"), created = false))
        assertEquals(listOf(3), log.read(1).tasks.filter { it.id == 3 }.map { it.id })
        val latest = log.read(1).tasks.first { it.id == 3 }
        assertEquals(3, latest.revision)
        assertEquals(SharedTaskStatus.COMPLETED, latest.status)
        assertEquals(
            listOf(
                TeamBoardEventType.TASK_CREATED,
                TeamBoardEventType.TASK_CREATED,
                TeamBoardEventType.TASK_CREATED,
                TeamBoardEventType.TASK_UPDATED,
                TeamBoardEventType.TASK_UPDATED,
            ),
            eventLines(log.fileFor(1)).map { it.type },
        )
    }

    // ---------- 半截行 / 坏行 ----------

    @Test
    fun `trailing partial line dropped on read and repaired before append`() {
        val dir = newDir()
        val log = TeamBoardLog(dir)
        assertTrue(log.appendTask(5, task(1), created = true))
        val file = log.fileFor(5)

        // 模拟崩溃：文件尾是半个 JSON，且没有换行结尾
        file.appendText("{\"v\":1,\"seq\":9,\"ts\":1,\"type\":\"task_updated\",\"payload\":{\"task\":")

        val degraded = log.read(5)
        assertTrue(degraded.trailingPartialDropped)
        assertEquals(1, degraded.tasks.size)

        // 追加前先截断修复：新事件不能拼到半截 JSON 后面（否则产生永久坏行）
        assertTrue(log.appendTask(5, task(2), created = true))
        val healed = log.read(5)
        assertFalse(healed.trailingPartialDropped)
        assertEquals(listOf(1, 2), healed.tasks.map { it.id })
        rawLines(file).filter { it.isNotBlank() }.forEach { line ->
            assertNotNull("每行都必须是合法 JSON：$line", runCatching { rawJson.parseToJsonElement(line) }.getOrNull())
        }
        // 半截行的 seq(9) 不被采信：修复后 seq 从已提交的最大 seq 继续
        assertEquals(listOf(1L, 2L), eventLines(file).map { it.seq })
    }

    @Test
    fun `corrupt middle line is ignored and later events replay`() {
        val log = TeamBoardLog(newDir())
        assertTrue(log.appendTask(1, task(1), created = true))
        // 中间坏行（文件仍以换行结尾 → 不是"崩溃半截"）
        log.fileFor(1).appendText("not-json-at-all\n")
        assertTrue(log.appendTask(1, task(2), created = true))

        val read = log.read(1)
        assertFalse(read.incompatible)
        assertFalse(read.trailingPartialDropped)
        assertEquals(listOf(1, 2), read.tasks.map { it.id })
    }

    @Test
    fun `unknown event types are ignored for forward compatibility`() {
        val log = TeamBoardLog(newDir())
        assertTrue(log.appendTask(8, task(1), created = true))
        log.fileFor(8).appendText("{\"v\":1,\"seq\":2,\"ts\":2,\"type\":\"future_event\",\"payload\":{}}\n")

        val read = log.read(8)
        assertFalse(read.incompatible)
        assertEquals(listOf(1), read.tasks.map { it.id })
        assertTrue(read.mails.isEmpty())
    }

    // ---------- 版本/格式不兼容：只读不写 ----------

    @Test
    fun `future header version is incompatible and read only`() {
        val log = TeamBoardLog(newDir())
        val file = log.fileFor(4)
        file.writeText(
            "{\"format\":\"kai-team-board\",\"version\":2,\"conversationId\":4,\"createdAt\":1}\n" +
                "{\"v\":2,\"seq\":1,\"ts\":1,\"type\":\"task_created\",\"payload\":{\"task\":{\"id\":1,\"revision\":1,\"subject\":\"x\"}}}\n",
        )
        val sizeBefore = file.length()

        val read = log.read(4)
        assertTrue(read.incompatible)
        assertTrue(read.tasks.isEmpty())
        assertTrue(read.mails.isEmpty())

        // 不兼容文件绝不能追加（会把新格式写进旧文件）
        assertFalse(log.appendTask(4, task(2), created = true))
        assertEquals(sizeBefore, file.length())
    }

    @Test
    fun `unknown format is incompatible and read only`() {
        val log = TeamBoardLog(newDir())
        val file = log.fileFor(4)
        file.writeText("{\"format\":\"some-other-log\",\"version\":1,\"conversationId\":4,\"createdAt\":1}\n")
        assertTrue(log.read(4).incompatible)
        assertFalse(log.appendTask(4, task(1), created = true))
    }

    @Test
    fun `header conversation mismatch is incompatible and read only`() {
        val log = TeamBoardLog(newDir())
        val file = log.fileFor(5)
        file.writeText("{\"format\":\"kai-team-board\",\"version\":1,\"conversationId\":6,\"createdAt\":1}\n")
        assertTrue(log.read(5).incompatible)
        assertFalse(log.appendTask(5, task(1), created = true))
    }

    // ---------- 邮箱 ----------

    @Test
    fun `broadcast mail keeps null recipient`() {
        val log = TeamBoardLog(newDir())
        assertTrue(log.appendMail(2, mail(1, to = null, text = "  全体注意  ")))
        val mails = log.read(2).mails
        assertEquals(1, mails.size)
        assertNull(mails[0].to)
        assertEquals("  全体注意  ", mails[0].text) // 日志层不替调用方 trim（规范化在 SharedTaskLogic）
    }

    @Test
    fun `mails replay in append order`() {
        val log = TeamBoardLog(newDir())
        assertTrue(log.appendMail(1, mail(2, text = "second")))
        assertTrue(log.appendMail(1, mail(1, text = "first")))
        assertEquals(listOf(2, 1), log.read(1).mails.map { it.id })
    }

    // ---------- seq 单调 / 并发 / 目录 ----------

    @Test
    fun `seq increments monotonically in one instance`() {
        val log = TeamBoardLog(newDir())
        assertTrue(log.appendTask(1, task(1), created = true))
        assertTrue(log.appendMail(1, mail(1)))
        assertTrue(log.appendTask(1, task(1, revision = 2), created = false))
        assertTrue(log.appendMail(1, mail(2)))
        assertTrue(log.appendTask(1, task(2), created = true))
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), eventLines(log.fileFor(1)).map { it.seq })
    }

    @Test
    fun `concurrent appends keep seq unique and monotonic`() {
        val log = TeamBoardLog(newDir())
        val threads = 8
        val perThread = 5
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val failures = ConcurrentLinkedQueue<Int>()
        try {
            repeat(threads) { worker ->
                pool.execute {
                    start.await()
                    repeat(perThread) { index ->
                        val id = worker * perThread + index + 1
                        if (!log.appendTask(1, task(id), created = true)) failures += id
                    }
                    done.countDown()
                }
            }
            start.countDown()
            assertTrue(done.await(30, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
        assertTrue("append 失败：$failures", failures.isEmpty())

        // 同实例串行化后：文件顺序即 seq 顺序，且严格 1..N（无重复/无跳号）
        assertEquals((1L..(threads * perThread).toLong()).toList(), eventLines(log.fileFor(1)).map { it.seq })
        assertEquals(threads * perThread, log.read(1).tasks.size)
    }

    @Test
    fun `read missing conversation returns empty result without flags`() {
        val read = TeamBoardLog(newDir()).read(999)
        assertTrue(read.tasks.isEmpty())
        assertTrue(read.mails.isEmpty())
        assertFalse(read.incompatible)
        assertFalse(read.trailingPartialDropped)
    }

    @Test
    fun `append creates the board directory automatically`() {
        val nested = newDir().resolve("nested").resolve("boards")
        val log = TeamBoardLog(nested)
        assertTrue(log.appendTask(1, task(1), created = true))
        assertTrue(log.fileFor(1).isFile)
    }

    @Test
    fun `append returns false instead of throwing when directory cannot be created`() {
        val parent = newDir()
        val blocked = parent.resolve("team-board")
        blocked.writeText("不是目录") // 占位成普通文件：后续 mkdirs 必失败
        val log = TeamBoardLog(blocked)
        assertFalse(log.appendTask(1, task(1), created = true))
        // read 同样不能抛：空结果（日志层失败不能把主任务打崩）
        val read = log.read(1)
        assertTrue(read.tasks.isEmpty())
        assertFalse(read.incompatible)
    }

    // ---------- 与 SharedTaskLogic 的端到端往返（模拟 Lead 的 store 用法） ----------

    @Test
    fun `store-like roundtrip survives restart and keeps tombstones for id continuity`() {
        val dir = newDir()
        val log = TeamBoardLog(dir)
        val tasks = LinkedHashMap<Int, SharedTask>()

        // 建 3 个任务：纯逻辑算快照 → 追加日志
        repeat(3) { index ->
            val created = (SharedTaskLogic.create(
                tasks,
                SharedTaskLogic.CreateRequest(subject = "任务${index + 1}"),
            ) as SharedTaskLogic.CreateResult.Ok).task
            tasks[created.id] = created
            assertTrue(log.appendTask(1, created, created = true))
        }
        // 删掉 #2（墓碑）
        val deleted = (SharedTaskLogic.update(
            tasks,
            SharedTaskLogic.UpdateRequest(2, 1, SharedTaskLogic.UpdateAction.DELETE),
        ) as SharedTaskLogic.UpdateResult.Ok).task
        tasks[deleted.id] = deleted
        assertTrue(log.appendTask(1, deleted, created = false))

        // 重启：从日志恢复的 Map 必须保留墓碑，否则 id 会被复用（破坏回放/审计身份）
        val restored = TeamBoardLog(dir).read(1).tasks.associateBy { it.id }
        assertEquals(listOf(1, 2, 3), restored.keys.sorted())
        assertEquals(SharedTaskStatus.DELETED, restored.getValue(2).status)
        assertEquals(listOf(1, 3), SharedTaskLogic.views(restored).map { it.task.id })

        // 继续建任务：id 接在墓碑之后 = 4；新实例追加的 seq 也从文件末尾恢复
        val next = (SharedTaskLogic.create(
            restored,
            SharedTaskLogic.CreateRequest(subject = "第四件事"),
        ) as SharedTaskLogic.CreateResult.Ok).task
        assertEquals(4, next.id)
        assertTrue(TeamBoardLog(dir).appendTask(1, next, created = true))
        assertEquals(listOf(1, 3, 4), SharedTaskLogic.views(TeamBoardLog(dir).read(1).tasks.associateBy { it.id }).map { it.task.id })
        // 3 条创建 + 1 条删除 + 1 条创建 = seq 1..5（跨实例也连续）
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), eventLines(TeamBoardLog(dir).fileFor(1)).map { it.seq })
    }
}
