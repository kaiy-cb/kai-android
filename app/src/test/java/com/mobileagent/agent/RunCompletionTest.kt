package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 完成判定（2026-11-10）：计划/todo 收口 + 强验收，缺一不可。 */
class RunCompletionTest {

    private fun step(id: String, status: String, evidence: String? = null) =
        PlanStep(id = id, title = "步骤 $id", status = status, evidence = evidence)

    @Test
    fun `all closed is complete`() {
        val verdict = RunCompletionGate.evaluate(planOpen = 0, todoOpen = 0, mutated = true, strongVerified = true)
        assertFalse(verdict.incomplete)
        assertFalse(verdict.missingStrongAcceptance)
        assertEquals("本轮已完成。", verdict.notice())
    }

    @Test
    fun `open plan steps make the run incomplete`() {
        val verdict = RunCompletionGate.evaluate(planOpen = 2, todoOpen = 0, mutated = false, strongVerified = false)
        assertTrue(verdict.incomplete)
        assertTrue(verdict.notice().contains("计划还有 2 步未完成"))
        assertTrue(verdict.notice().contains(RunCompletionGate.RESUME_HINT))
    }

    @Test
    fun `open todos make the run incomplete`() {
        val verdict = RunCompletionGate.evaluate(planOpen = 0, todoOpen = 3, mutated = false, strongVerified = false)
        assertTrue(verdict.incomplete)
        assertTrue(verdict.notice().contains("待办还有 3 项未完成"))
    }

    @Test
    fun `a write without strong acceptance is incomplete`() {
        val verdict = RunCompletionGate.evaluate(planOpen = 0, todoOpen = 0, mutated = true, strongVerified = false)
        assertTrue(verdict.incomplete)
        assertTrue(verdict.missingStrongAcceptance)
        assertTrue(verdict.notice().contains("缺少可核验的验收"))
    }

    @Test
    fun `no write means acceptance is not required`() {
        val verdict = RunCompletionGate.evaluate(planOpen = 0, todoOpen = 0, mutated = false, strongVerified = false)
        assertFalse(verdict.incomplete)
    }

    @Test
    fun `failed plan steps need a reason to count as closed`() {
        assertEquals(0, RunCompletionGate.planOpenCount(listOf(step("1", "done", "已构建通过"))))
        assertEquals(1, RunCompletionGate.planOpenCount(listOf(step("1", "failed"))))
        assertEquals(0, RunCompletionGate.planOpenCount(listOf(step("1", "failed", "环境缺 NDK，已给替代方案"))))
        assertEquals(1, RunCompletionGate.planOpenCount(listOf(step("1", "blocked"))))
        assertEquals(0, RunCompletionGate.planOpenCount(listOf(step("1", "blocked", "等用户提供签名"))))
        assertEquals(2, RunCompletionGate.planOpenCount(listOf(step("1", "in_progress"), step("2", "pending"))))
    }

    @Test
    fun `todo open count ignores done items`() {
        val items = listOf(
            TodoItem("读代码", "done"),
            TodoItem("改代码", "in_progress"),
            TodoItem("跑测试", "pending"),
        )
        assertEquals(2, RunCompletionGate.todoOpenCount(items))
    }

    @Test
    fun `removing unfinished todos is detected and confirmed explicitly`() {
        val previous = listOf(
            TodoItem("读代码", "done"),
            TodoItem("改代码", "in_progress"),
            TodoItem("跑测试", "pending"),
        )
        val updated = listOf(TodoItem("读代码", "done"))
        assertEquals(
            listOf("改代码", "跑测试"),
            RunCompletionGate.removedOpenTodos(previous, updated),
        )
        // 删除已完成条目不拦。
        assertTrue(RunCompletionGate.removedOpenTodos(previous, previous - previous[0]).isEmpty())
        // 没写过清单时无所谓。
        assertTrue(RunCompletionGate.removedOpenTodos(emptyList(), updated).isEmpty())
    }

    @Test
    fun `todo gate message distinguishes deletion from unfinished work`() {
        val deleted = RunCompletionGate.todoGateMessage(0, listOf("改代码"))
        assertTrue(deleted.contains("删除未完成事项需要确认"))
        assertTrue(deleted.contains("confirm_delete=true"))
        val open = RunCompletionGate.todoGateMessage(2, emptyList())
        assertTrue(open.contains("还有 2 项未完成"))
        assertFalse(open.contains("confirm_delete=true"))
    }
}
