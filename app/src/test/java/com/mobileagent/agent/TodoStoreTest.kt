package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Bug 1 回归：任务终止后清单必须彻底消失，切走再切回不得复活；
 * 且任务不在运行时，in_progress 不允许再画成转圈。
 */
class TodoStoreTest {

    private fun item(text: String, status: String) = TodoItem(text, status)

    private val four = listOf(
        item("阅读当前 UI 代码", "in_progress"),
        item("优化 UI 代码", "pending"),
        item("编译项目", "pending"),
        item("交付产物并总结", "pending"),
    )

    @Test
    fun `keeps todos while the run is alive`() {
        val store = TodoStore()
        store.onUpdate(7L, four)
        assertEquals(4, store.forConversation(7L).size)
        assertTrue(store.forConversation(7L)[0].isInProgress)
    }

    @Test
    fun `run ended clears the list for refusal error and cancel alike`() {
        val store = TodoStore()
        store.onUpdate(7L, four)
        store.onRunEnded(7L)
        assertEquals(0, store.forConversation(7L).size)
    }

    @Test
    fun `switching away and back does not revive a finished list`() {
        val store = TodoStore()
        store.onUpdate(7L, four)
        store.onRunEnded(7L)
        // 模拟：切到别的会话，再切回来读缓存
        store.onUpdate(9L, listOf(item("别的会话", "pending")))
        assertEquals(0, store.forConversation(7L).size)
        assertEquals(1, store.forConversation(9L).size)
    }

    @Test
    fun `other conversations are untouched`() {
        val store = TodoStore()
        store.onUpdate(1L, four)
        store.onUpdate(2L, listOf(item("会话二的清单", "in_progress")))
        store.onRunEnded(1L)
        assertEquals(0, store.forConversation(1L).size)
        assertEquals(1, store.forConversation(2L).size)
    }

    @Test
    fun `empty update and null conversation are safe`() {
        val store = TodoStore()
        store.onUpdate(3L, four)
        store.onUpdate(3L, emptyList())
        assertEquals(0, store.forConversation(3L).size)
        assertEquals(0, store.forConversation(null).size)
    }

    @Test
    fun `clearAll wipes every conversation`() {
        val store = TodoStore()
        store.onUpdate(1L, four)
        store.onUpdate(2L, four)
        store.clearAll()
        assertEquals(0, store.forConversation(1L).size)
        assertEquals(0, store.forConversation(2L).size)
    }

    @Test
    fun `spinner only shows while the task is actually running`() {
        val running = item("进行中", "in_progress")
        assertEquals(TodoRowState.RUNNING, todoRowState(running, running = true))
        // 任务已结束却残留 in_progress → 退化为待办圆圈，绝不继续转圈
        assertEquals(TodoRowState.PENDING, todoRowState(running, running = false))
        assertEquals(TodoRowState.DONE, todoRowState(item("完成", "done"), running = false))
        assertEquals(TodoRowState.DONE, todoRowState(item("完成", "done"), running = true))
        assertEquals(TodoRowState.PENDING, todoRowState(item("待办", "pending"), running = true))
    }
}
