package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskPlannerTest {

    @Test
    fun `parse three numbered steps`() {
        val steps = TaskPlanner.parsePlan(
            "1. 读取现有配置\n2. 修改目标页面\n3. 运行验证",
        )
        assertEquals(3, steps.size)
        assertEquals("读取现有配置", steps[0])
    }

    @Test
    fun `rejects unstructured or too few steps`() {
        assertTrue(TaskPlanner.parsePlan("我先看看，然后动手").isEmpty())
        assertTrue(TaskPlanner.parsePlan("1. 只有一步").isEmpty())
    }
}
