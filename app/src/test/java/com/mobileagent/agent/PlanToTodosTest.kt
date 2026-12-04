package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * plan → 界面任务清单的映射（2026-11-02 用户反馈：模型改用 plan 后清单卡片不出现）。
 */
class PlanToTodosTest {

    private fun plan(vararg steps: PlanStep) = TaskPlan(
        conversationId = 1L,
        goal = "做一个游戏",
        steps = steps.toList(),
    )

    @Test
    fun `empty or missing plan means no card`() {
        assertTrue(planToTodoItems(null).isEmpty())
        assertTrue(planToTodoItems(plan()).isEmpty())
    }

    @Test
    fun `maps three visible statuses`() {
        val items = planToTodoItems(
            plan(
                PlanStep(id = "step-1", title = "设计骨架", status = "pending"),
                PlanStep(id = "step-2", title = "实现画面", status = "in_progress"),
                PlanStep(id = "step-3", title = "构建验收", status = "done", evidence = "assembleDebug OK"),
            ),
        )
        assertEquals(listOf("设计骨架", "实现画面", "构建验收"), items.map { it.text })
        assertEquals(listOf("pending", "in_progress", "done"), items.map { it.status })
        assertEquals(1, items.count { it.isDone })
        assertEquals(1, items.count { it.isInProgress })
    }

    @Test
    fun `failed step stays visible and is marked`() {
        val items = planToTodoItems(plan(PlanStep(id = "step-1", title = "打包 APK", status = "failed")))
        assertEquals(1, items.size)
        assertTrue("失败步骤必须留在清单里并标注", items[0].text.contains("失败"))
        assertEquals("pending", items[0].status)
    }
}
