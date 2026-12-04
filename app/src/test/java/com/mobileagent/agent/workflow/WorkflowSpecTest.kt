package com.mobileagent.agent.workflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1.3 步2（durable workflow）纯逻辑：任务书校验 + 续跑计划。
 *
 * 重点不是"能解析"，而是**续跑语义**：中断/待跑要重跑、完成要复用、失败不自动重跑、下游被跳过。
 * 这些规则一旦错，真机上就会出现"重复执行已完成步骤"或"依赖失败还继续跑"的灾难。
 */
class WorkflowSpecTest {

    private fun step(
        id: Int,
        dependsOn: List<Int> = emptyList(),
        task: String = "做第 $id 步",
        title: String = "步骤 $id",
    ) = WorkflowStep(
        id = id,
        title = title,
        agentName = "成员$id",
        roleId = "RESEARCHER",
        task = task,
        dependsOn = dependsOn,
    )

    private fun spec(vararg steps: WorkflowStep, runId: String = "wf-1700000000000-0001") = WorkflowSpec(
        runId = runId,
        conversationId = 7L,
        teamName = "团队",
        mission = "目标",
        steps = steps.toList(),
        createdAt = 1_700_000_000_000L,
    )

    // ---------------------------------------------------------------- validate

    @Test
    fun `valid spec passes`() {
        assertNull(spec(step(1), step(2, listOf(1))).validate())
    }

    @Test
    fun `run id must be path safe`() {
        assertTrue(spec(step(1), runId = "../evil").validate()!!.contains("runId"))
        assertTrue(spec(step(1), runId = "a b").validate()!!.contains("runId"))
        assertTrue(spec(step(1), runId = "").validate()!!.contains("runId"))
    }

    @Test
    fun `ids must be continuous from one`() {
        assertTrue(spec(step(2)).validate()!!.contains("连续"))
        assertTrue(spec(step(1), step(1)).validate()!!.contains("重复"))
        assertTrue(spec(step(0)).validate()!!.contains("从 1 开始"))
    }

    @Test
    fun `dependencies must point to earlier existing steps`() {
        assertTrue(spec(step(1), step(2, listOf(2))).validate()!!.contains("更早"))
        assertTrue(spec(step(2, listOf(1))).validate()!!.contains("不存在"))
        assertTrue(spec(step(1), step(2, listOf(1, 1))).validate()!!.contains("重复项"))
        // 合法：第二步依赖第一步
        assertNull(spec(step(1), step(2, listOf(1))).validate())
    }

    @Test
    fun `empty task or title rejected`() {
        assertTrue(spec(step(1, title = " ")).validate()!!.contains("title"))
        assertTrue(spec(step(1, task = " ")).validate()!!.contains("task"))
    }

    @Test
    fun `too many steps rejected`() {
        val steps = (1..WorkflowSpec.MAX_STEPS + 1).map { step(it) }
        assertTrue(spec(*steps.toTypedArray()).validate()!!.contains("最多"))
    }

    // ---------------------------------------------------------------- runId

    @Test
    fun `new run id is stable readable and unique by salt`() {
        assertEquals("wf-1700000000000-0042", WorkflowPlan.newRunId(1_700_000_000_000L, 42))
        assertEquals("wf-1700000000000-0007", WorkflowPlan.newRunId(1_700_000_000_000L, 7))
        assertTrue(WorkflowPlan.newRunId(1L, -5).endsWith("-0005"))
    }

    // ---------------------------------------------------------------- planResume

    private fun state(
        spec: WorkflowSpec,
        statuses: Map<Int, WorkflowStepStatus>,
        summaries: Map<Int, String> = emptyMap(),
        finished: Boolean = false,
    ) = WorkflowState(
        spec = spec,
        steps = spec.steps.associate { it.id to WorkflowStepState(status = statuses[it.id] ?: WorkflowStepStatus.PENDING, summary = summaries[it.id].orEmpty()) },
        finished = finished,
        ok = false,
    )

    @Test
    fun `resume reruns pending and interrupted steps and reuses done summaries`() {
        val s = spec(step(1), step(2, listOf(1)), step(3, listOf(2)))
        val plan = WorkflowPlan.planResume(
            state(
                s,
                statuses = mapOf(
                    1 to WorkflowStepStatus.DONE,
                    2 to WorkflowStepStatus.RUNNING, // 进程被杀：只写了 step_started
                    3 to WorkflowStepStatus.PENDING,
                ),
                summaries = mapOf(1 to "第一步结论"),
            ),
        )
        assertEquals(listOf(2, 3), plan.toRun)
        assertEquals("第一步结论", plan.reuseSummaries[1])
        assertFalse(plan.nothingToDo)
        assertTrue(plan.message.contains("#2"))
        assertTrue(plan.message.contains("复用"))
        assertTrue(plan.skipped.isEmpty())
    }

    @Test
    fun `failed step is not rerun and its downstream is skipped transitively`() {
        val s = spec(step(1), step(2, listOf(1)), step(3, listOf(2)))
        val plan = WorkflowPlan.planResume(
            state(
                s,
                statuses = mapOf(
                    1 to WorkflowStepStatus.FAILED,
                    2 to WorkflowStepStatus.PENDING,
                    3 to WorkflowStepStatus.PENDING,
                ),
            ),
        )
        assertEquals(emptyList<Int>(), plan.toRun)
        assertEquals(listOf(2, 3), plan.skipped)
        assertTrue(plan.nothingToDo)
        assertTrue(plan.message.contains("失败"))
    }

    @Test
    fun `independent pending step still runs when another branch failed`() {
        val s = spec(step(1), step(2, listOf(1)), step(3))
        val plan = WorkflowPlan.planResume(
            state(
                s,
                statuses = mapOf(
                    1 to WorkflowStepStatus.FAILED,
                    3 to WorkflowStepStatus.PENDING,
                ),
            ),
        )
        assertEquals(listOf(3), plan.toRun)
        assertEquals(listOf(2), plan.skipped)
        assertFalse(plan.nothingToDo)
    }

    @Test
    fun `nothing to do when all steps finished`() {
        val s = spec(step(1), step(2, listOf(1)))
        val plan = WorkflowPlan.planResume(
            state(
                s,
                statuses = mapOf(1 to WorkflowStepStatus.DONE, 2 to WorkflowStepStatus.DONE),
                summaries = mapOf(1 to "a", 2 to "b"),
                finished = true,
            ),
        )
        assertTrue(plan.nothingToDo)
        assertEquals(2, plan.reuseSummaries.size)
        assertTrue(plan.message.contains("完成 2 步"))
    }

    @Test
    fun `explicit finished state is done`() {
        val s = spec(step(1))
        assertTrue(state(s, mapOf(1 to WorkflowStepStatus.DONE), finished = true).isDone())
        assertFalse(state(s, mapOf(1 to WorkflowStepStatus.PENDING)).isDone())
        assertTrue(state(s, mapOf(1 to WorkflowStepStatus.FAILED), finished = true).isDone())
    }

    @Test
    fun `blank summary is not reused`() {
        val s = spec(step(1))
        val plan = WorkflowPlan.planResume(
            state(s, mapOf(1 to WorkflowStepStatus.DONE), summaries = mapOf(1 to "   ")),
        )
        assertNull(plan.reuseSummaries[1])
    }
}
