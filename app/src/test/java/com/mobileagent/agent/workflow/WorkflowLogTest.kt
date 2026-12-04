package com.mobileagent.agent.workflow

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1.3 步2 durable workflow journal：只追加、可重放、断电/半截行容忍、进程重启可续跑。
 *
 * 这些断言对应真机上会发生的事：App 被系统杀掉时 journal 只写了 `step_started`；
 * 重放必须能识别"这步没完成"（RUNNING）而不是当成完成，也不能因为最后一行写一半就读不出整份。
 */
class WorkflowLogTest {

    private val dir: File = Files.createTempDirectory("kai-workflow-test").toFile()

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun spec(
        runId: String = "wf-1000-0001",
        conversationId: Long = 1L,
        stepCount: Int = 2,
        createdAt: Long = 1_000L,
    ): WorkflowSpec = WorkflowSpec(
        runId = runId,
        conversationId = conversationId,
        teamName = "团队",
        mission = "目标",
        steps = (1..stepCount).map { id ->
            WorkflowStep(
                id = id,
                title = "步骤 $id",
                agentName = "成员$id",
                roleId = "RESEARCHER",
                task = "做第 $id 步",
                dependsOn = if (id > 1) listOf(id - 1) else emptyList(),
            )
        },
        createdAt = createdAt,
    )

    private fun log() = WorkflowLog(dir)

    // ---------------------------------------------------------------- 基本 roundtrip

    @Test
    fun `start then read gives all pending steps`() {
        val log = log()
        assertTrue(log.start(spec()))
        val state = log.read("wf-1000-0001")!!
        assertEquals(2, state.total)
        assertEquals(WorkflowStepStatus.PENDING, state.statusOf(1))
        assertEquals(WorkflowStepStatus.PENDING, state.statusOf(2))
        assertFalse(state.isDone())
    }

    @Test
    fun `step lifecycle replays to done state`() {
        val log = log()
        log.start(spec())
        log.stepStarted("wf-1000-0001", 1, 1_100L)
        log.stepFinished("wf-1000-0001", 1, true, "第一段结论", null, 250L, 1_200L)
        log.stepStarted("wf-1000-0001", 2, 1_300L)
        val mid = log.read("wf-1000-0001")!!
        assertEquals(WorkflowStepStatus.DONE, mid.statusOf(1))
        assertEquals("第一段结论", mid.summaryOf(1))
        assertEquals(WorkflowStepStatus.RUNNING, mid.statusOf(2))
        assertFalse("还有 RUNNING 步骤不能算结束", mid.isDone())

        log.stepFinished("wf-1000-0001", 2, true, "第二段结论", null, 300L, 1_400L)
        log.finish("wf-1000-0001", true, 1_500L)
        val done = log.read("wf-1000-0001")!!
        assertTrue(done.isDone())
        assertTrue(done.ok)
        assertEquals(2, done.doneCount)
        assertEquals(0, done.failedCount)
    }

    @Test
    fun `failed step replays with error and failed count`() {
        val log = log()
        log.start(spec())
        log.stepStarted("wf-1000-0001", 1, 1_100L)
        log.stepFinished("wf-1000-0001", 1, false, "", "模型不可用", 100L, 1_200L)
        val state = log.read("wf-1000-0001")!!
        assertEquals(WorkflowStepStatus.FAILED, state.statusOf(1))
        assertEquals(1, state.failedCount)
        assertEquals("模型不可用", state.steps[1]?.error)
    }

    @Test
    fun `run id must match header and file name`() {
        val log = log()
        log.start(spec())
        assertNull("文件名不匹配", log.read("wf-2000-0002"))
        assertNull("路径分隔符直接拒绝", log.read("../wf-1000-0001"))
        assertNull("不存在", log.read("wf-9999-9999"))
    }

    @Test
    fun `duplicate start does not overwrite existing journal`() {
        val log = log()
        assertTrue(log.start(spec()))
        log.stepFinished("wf-1000-0001", 1, true, "结论", null, 1L, 2L)
        assertFalse("重复 start 必须失败，避免覆盖历史", log.start(spec()))
        assertEquals("结论", log.read("wf-1000-0001")!!.summaryOf(1))
    }

    @Test
    fun `invalid spec is rejected by start`() {
        val log = log()
        assertFalse(log.start(spec().copy(steps = emptyList())))
        assertFalse(log.start(spec(runId = "bad id")))
    }

    // ---------------------------------------------------------------- 容错

    @Test
    fun `truncated last line is ignored but earlier state survives`() {
        val log = log()
        log.start(spec())
        log.stepStarted("wf-1000-0001", 1, 1_100L)
        log.stepFinished("wf-1000-0001", 1, true, "结论", null, 1L, 1_200L)
        val file = log.fileFor("wf-1000-0001")
        file.appendText("""{"v":1,"seq":3,"ts":1300,"type":"step_star""") // 断电写一半
        val state = log.read("wf-1000-0001")!!
        assertEquals(WorkflowStepStatus.DONE, state.statusOf(1))
        assertEquals(WorkflowStepStatus.PENDING, state.statusOf(2))
    }

    @Test
    fun `unknown events and broken middle lines are skipped`() {
        val log = log()
        log.start(spec())
        val file = log.fileFor("wf-1000-0001")
        file.appendText("not-json\n")
        file.appendText("""{"v":1,"seq":9,"ts":1,"type":"future_event","x":1}""" + "\n")
        log.stepFinished("wf-1000-0001", 1, true, "好", null, 1L, 2L)
        assertEquals("好", log.read("wf-1000-0001")!!.summaryOf(1))
    }

    @Test
    fun `incompatible header is rejected`() {
        val log = log()
        log.start(spec())
        val file = log.fileFor("wf-1000-0001")
        val text = file.readText().replace("\"version\":1", "\"version\":99")
        file.writeText(text)
        assertNull(log.read("wf-1000-0001"))
        // 不兼容文件不应被 unfinished 当成可续跑任务
        assertNull(log.unfinished(1L))
    }

    @Test
    fun `foreign header format is rejected`() {
        val log = log()
        val file = log.fileFor("wf-1000-0001")
        file.writeText("""{"format":"something-else","version":1,"runId":"wf-1000-0001"}""" + "\n")
        assertNull(log.read("wf-1000-0001"))
    }

    @Test
    fun `seq keeps increasing across log instances`() {
        val log = log()
        log.start(spec())
        log.stepFinished("wf-1000-0001", 1, true, "a", null, 1L, 2L)
        val log2 = WorkflowLog(dir) // 模拟进程重启
        log2.stepFinished("wf-1000-0001", 2, true, "b", null, 1L, 3L)
        val seqs = log2.fileFor("wf-1000-0001").readLines()
            .drop(1)
            .mapNotNull { line -> runCatching { Regex("\"seq\":(\\d+)").find(line)!!.groupValues[1].toInt() }.getOrNull() }
        assertEquals(listOf(1, 2), seqs)
        assertEquals("b", log2.read("wf-1000-0001")!!.summaryOf(2))
    }

    @Test
    fun `append to missing run fails without creating file`() {
        val log = log()
        assertFalse(log.stepStarted("wf-4040-0000", 1, 1L))
        assertFalse(log.finish("wf-4040-0000", true, 1L))
        assertFalse(log.fileFor("wf-4040-0000").exists())
    }

    @Test
    fun `directory is created lazily`() {
        val nested = File(dir, "a/b/c")
        val log = WorkflowLog(nested)
        assertTrue(log.start(spec()))
        assertNotNull(log.read("wf-1000-0001"))
    }

    // ---------------------------------------------------------------- 查询

    @Test
    fun `unfinished picks latest unfinished run for the conversation`() {
        val log = log()
        log.start(spec(runId = "wf-1000-0001", conversationId = 1L, createdAt = 1_000L))
        log.start(spec(runId = "wf-2000-0002", conversationId = 1L, createdAt = 2_000L))
        log.stepFinished("wf-2000-0002", 1, true, "done", null, 1L, 3L)
        log.start(spec(runId = "wf-3000-0003", conversationId = 2L, createdAt = 3_000L))
        assertEquals("wf-2000-0002", log.unfinished(1L)?.spec?.runId)
        assertEquals("wf-3000-0003", log.unfinished(2L)?.spec?.runId)
    }

    @Test
    fun `finished run is not reported unfinished`() {
        val log = log()
        log.start(spec(runId = "wf-1000-0001"))
        log.stepFinished("wf-1000-0001", 1, true, "a", null, 1L, 2L)
        log.stepFinished("wf-1000-0001", 2, true, "b", null, 1L, 3L)
        log.finish("wf-1000-0001", true, 4L)
        assertNull(log.unfinished(1L))
    }

    @Test
    fun `recent sorts by creation desc and limits`() {
        val log = log()
        log.start(spec(runId = "wf-1000-0001", createdAt = 1_000L))
        log.start(spec(runId = "wf-2000-0002", createdAt = 2_000L))
        log.start(spec(runId = "wf-3000-0003", conversationId = 2L, createdAt = 3_000L))
        assertEquals(
            listOf("wf-2000-0002", "wf-1000-0001"),
            log.recent(1L).map { it.spec.runId },
        )
        assertEquals(listOf("wf-2000-0002"), log.recent(1L, limit = 1).map { it.spec.runId })
    }

    @Test
    fun `bad run id is rejected everywhere`() {
        val log = log()
        assertFalse(log.stepStarted("../x", 1, 1L))
        assertFalse(log.finish("a/b", true, 1L))
        assertNull(log.read("a/b"))
    }

    @Test
    fun `journal keeps full task text for resume`() {
        val log = log()
        log.start(spec())
        val state = log.read("wf-1000-0001")!!
        assertEquals("做第 2 步", state.spec.steps[1].task)
        assertEquals(listOf(1), state.spec.steps[1].dependsOn)
        assertEquals("成员2", state.spec.steps[1].agentName)
    }
}
