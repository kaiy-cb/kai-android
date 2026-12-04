package com.mobileagent.agent

import com.mobileagent.data.repo.AgentPack
import com.mobileagent.data.repo.CloudPackStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DoomLoopGuardTest {

    private fun recordTimes(tracker: DoomLoopTracker, times: Int, name: String, args: String) {
        repeat(times) { tracker.record(name, args) }
    }

    @Test
    fun blocksFourthIdenticalCall() {
        val tracker = DoomLoopTracker()
        repeat(3) {
            assertNull(tracker.blockedReason("read_file", """{"path":"/sdcard/a.txt"}"""))
            tracker.record("read_file", """{"path":"/sdcard/a.txt"}""")
        }
        val reason = tracker.blockedReason("read_file", """{"path":"/sdcard/a.txt"}""")
        assertNotNull(reason)
        assertTrue(reason!!.contains("read_file"))
        assertTrue(reason.contains("4"))
    }

    @Test
    fun allowsRepeatedUiClicksForAcceptanceTest() {
        // 连续点同一个按钮 5 次是验收测试，不是死循环；UI 工具给到 10 次上限。
        val tracker = DoomLoopTracker(window = 20)
        repeat(10) {
            assertNull(tracker.blockedReason("browser_click", """{"ref":"roll"}"""))
            tracker.record("browser_click", """{"ref":"roll"}""")
        }
        assertNotNull(tracker.blockedReason("browser_click", """{"ref":"roll"}"""))
    }

    @Test
    fun allowsDifferentArguments() {
        val tracker = DoomLoopTracker()
        recordTimes(tracker, 5, "read_file", """{"path":"/a"}""")
        assertNull(tracker.blockedReason("read_file", """{"path":"/b"}"""))
    }

    @Test
    fun normalizesJsonKeyOrderAndWhitespace() {
        val tracker = DoomLoopTracker()
        recordTimes(tracker, 3, "run_shell", """{"cmd":"ls","cwd":"/sdcard"}""")
        // 同一组参数，键顺序和空白不同 —— 必须视为同一调用
        assertNotNull(tracker.blockedReason("run_shell", """{ "cwd" : "/sdcard" , "cmd" : "ls" }"""))
    }

    @Test
    fun windowRollsForward() {
        val tracker = DoomLoopTracker(window = 4, priorRepeatLimit = 3)
        recordTimes(tracker, 3, "read_file", """{"path":"/sdcard/a"}""")
        assertNotNull(tracker.blockedReason("read_file", """{"path":"/sdcard/a"}"""))
        // 后续执行了别的调用，把旧记录挤出窗口后应恢复放行
        recordTimes(tracker, 3, "list_dir", """{"path":"/sdcard"}""")
        assertNull(tracker.blockedReason("read_file", """{"path":"/sdcard/a"}"""))
    }

    // ---------- Wave2-A：零参状态工具按"结果 hash 是否变化"刹车 ----------

    @Test
    fun zeroArgStateToolIsNotBlockedWhileResultKeepsChanging() {
        val tracker = DoomLoopTracker()
        // 正常用法：每读一次界面都会动（结果 hash 变化）→ 永远不该按次数误杀
        repeat(10) { i ->
            assertNull("第 ${i + 1} 次读屏不该被拦", tracker.blockedReason("dump_screen", "{}"))
            tracker.recordResult("dump_screen", "screen-$i")
        }
    }

    @Test
    fun zeroArgStateToolBlocksOnlyAfterSameResultRepeats() {
        val tracker = DoomLoopTracker()
        repeat(3) {
            assertNull(tracker.blockedReason("dump_screen", "{}"))
            tracker.recordResult("dump_screen", "same-screen")
        }
        val reason = tracker.blockedReason("dump_screen", "{}")
        assertNotNull("连续读到同一结果应被拦", reason)
        assertTrue("要提示状态没变：" + reason, reason!!.contains("完全相同"))
        // 拦截提示必须给出可执行出口（零参工具没有参数可改）
        assertTrue(reason.contains("tap") || reason.contains("wait"))
    }

    @Test
    fun changedResultResetsZeroArgStreak() {
        val tracker = DoomLoopTracker()
        repeat(3) { tracker.recordResult("dump_screen", "same") }
        tracker.recordResult("dump_screen", "changed") // 状态变了 → 计数重置为 1
        assertNull(tracker.blockedReason("dump_screen", "{}"))
    }

    @Test
    fun zeroArgToolDoesNotFillArgumentWindow() {
        val tracker = DoomLoopTracker()
        repeat(10) { tracker.record("dump_screen", "{}") }
        assertEquals(0, tracker.size())
        // 参数窗口不应被零参工具挤掉：普通工具仍按次数拦
        recordTimes(tracker, 3, "read_file", """{"path":"/a"}""")
        assertNotNull(tracker.blockedReason("read_file", """{"path":"/a"}"""))
    }

    @Test
    fun resultHashDistinguishesOkAndPayload() {
        assertEquals(DoomLoopTracker.resultHash(true, "a"), DoomLoopTracker.resultHash(true, "a"))
        assertTrue(DoomLoopTracker.resultHash(true, "a") != DoomLoopTracker.resultHash(false, "a"))
        assertTrue(DoomLoopTracker.resultHash(true, "a") != DoomLoopTracker.resultHash(true, "b"))
    }

    @Test
    fun stateIsolatesResultStreaksPerConversation() {
        DoomLoopState.clearAll()
        try {
            repeat(3) { DoomLoopState.recordResult(7L, "dump_screen", "same") }
            assertNotNull(DoomLoopState.blockedReason(7L, "dump_screen", "{}"))
            assertNull(DoomLoopState.blockedReason(8L, "dump_screen", "{}"))
        } finally {
            DoomLoopState.clearAll()
        }
    }

    @Test
    fun excludedToolsNeverBlocked() {
        val tracker = DoomLoopTracker()
        recordTimes(tracker, 10, "wait", """{"seconds":2}""")
        assertNull(tracker.blockedReason("wait", """{"seconds":2}"""))
        recordTimes(tracker, 10, "todo_write", """{"todos":[]}""")
        assertNull(tracker.blockedReason("todo_write", """{"todos":[]}"""))
    }

    @Test
    fun blockedCallIsNotRecordedSoItKeepsBlocking() {
        val tracker = DoomLoopTracker()
        recordTimes(tracker, 3, "read_file", """{"path":"/a"}""")
        assertNotNull(tracker.blockedReason("read_file", """{"path":"/a"}"""))
        assertNotNull(tracker.blockedReason("read_file", """{"path":"/a"}"""))
        // 没有记录拦截调用，窗口大小不变
        assertEquals(3, tracker.size())
    }

    @Test
    fun resetClearsHistory() {
        val tracker = DoomLoopTracker()
        recordTimes(tracker, 3, "read_file", """{"path":"/a"}""")
        assertNotNull(tracker.blockedReason("read_file", """{"path":"/a"}"""))
        tracker.reset()
        assertNull(tracker.blockedReason("read_file", """{"path":"/a"}"""))
    }

    @Test
    fun emptyArgumentsAreNormalized() {
        assertEquals("{}", DoomLoopTracker.normalizeArgs(""))
        assertEquals("{}", DoomLoopTracker.normalizeArgs("   "))
    }

    @Test
    fun blockedReasonWordingComesFromCloudPackWithRuntimeFacts() {
        // 2026-10-28 方法论上云：刹车话术正文走云端，本地只留短兜底；
        // 工具名/次数/streak 这些运行时事实必须仍由客户端替换进去。
        CloudPackStore.install(
            AgentPack(
                version = 1,
                prompts = mapOf(
                    "gate.doom_loop_state" to "云端刹车：<tool> 连续 <streak> 次结果相同",
                    "gate.doom_loop_args" to "云端刹车：<tool> 重复 <repeated> 次，第 <next> 次已拦",
                ),
            ),
        )
        try {
            val tracker = DoomLoopTracker()
            recordTimes(tracker, 3, "read_file", """{"path":"/a"}""")
            val argsReason = tracker.blockedReason("read_file", """{"path":"/a"}""")!!
            assertTrue(argsReason, argsReason.contains("read_file"))
            assertTrue(argsReason, argsReason.contains("重复 3 次"))
            assertTrue(argsReason, argsReason.contains("第 4 次"))

            val stateTracker = DoomLoopTracker()
            repeat(3) { stateTracker.recordResult("dump_screen", "same") }
            val stateReason = stateTracker.blockedReason("dump_screen", "{}")!!
            assertTrue(stateReason, stateReason.contains("dump_screen"))
            assertTrue(stateReason, stateReason.contains("连续 3 次"))
        } finally {
            CloudPackStore.clear()
        }
    }

    @Test
    fun stateIsolatesConversations() {
        DoomLoopState.clearAll()
        try {
            recordTimes(1L)
            assertNotNull(DoomLoopState.blockedReason(1L, "read_file", """{"path":"/a"}"""))
            assertNull(DoomLoopState.blockedReason(2L, "read_file", """{"path":"/a"}"""))
        } finally {
            DoomLoopState.clearAll()
        }
    }

    @Test
    fun stateResetOnlyClearsThatConversation() {
        DoomLoopState.clearAll()
        try {
            recordTimes(3L)
            recordTimes(4L)
            DoomLoopState.reset(3L)
            assertNull(DoomLoopState.blockedReason(3L, "read_file", """{"path":"/a"}"""))
            assertNotNull(DoomLoopState.blockedReason(4L, "read_file", """{"path":"/a"}"""))
        } finally {
            DoomLoopState.clearAll()
        }
    }

    private fun recordTimes(conversationId: Long) {
        repeat(3) {
            DoomLoopState.record(conversationId, "read_file", """{"path":"/a"}""")
        }
    }
}

