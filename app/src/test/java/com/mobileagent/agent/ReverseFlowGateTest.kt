package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 逆向一条龙阶段闸门（Batch C v1）单测。
 *
 * 覆盖：工具→阶段映射、纯函数不可变性、提示顺序与步数门槛、提示次数上限、
 * 非 REVERSE 档/小任务不打扰、收尾缺口说明。
 */
class ReverseFlowGateTest {

    // ---- 工具映射 ----

    @Test
    fun `triage tools mark triage stage`() {
        assertEquals(ReverseFlowGate.Stage.TRIAGE, ReverseFlowGate.stageOf("apk_info"))
        assertEquals(ReverseFlowGate.Stage.TRIAGE, ReverseFlowGate.stageOf("probe_env"))
        assertEquals(ReverseFlowGate.Stage.TRIAGE, ReverseFlowGate.stageOf("use_skill"))
    }

    @Test
    fun `analyze hook report tools map to their stages`() {
        assertEquals(ReverseFlowGate.Stage.ANALYZE, ReverseFlowGate.stageOf("run_shell"))
        assertEquals(ReverseFlowGate.Stage.ANALYZE, ReverseFlowGate.stageOf("cloud_ide"))
        assertEquals(ReverseFlowGate.Stage.HOOK, ReverseFlowGate.stageOf("frida_deploy"))
        assertEquals(ReverseFlowGate.Stage.HOOK, ReverseFlowGate.stageOf("capture_workbench"))
        assertEquals(ReverseFlowGate.Stage.REPORT, ReverseFlowGate.stageOf("write_file"))
        assertEquals(ReverseFlowGate.Stage.REPORT, ReverseFlowGate.stageOf("present"))
    }

    @Test
    fun `unknown tool keeps state unchanged`() {
        val before = ReverseFlowGate.State()
        assertEquals(before, ReverseFlowGate.record(before, "web_search"))
        assertNull(ReverseFlowGate.stageOf("todo_write"))
    }

    @Test
    fun `record is pure and idempotent`() {
        val before = ReverseFlowGate.State()
        val after = ReverseFlowGate.record(before, "apk_info")
        assertTrue(after.stages.contains(ReverseFlowGate.Stage.TRIAGE))
        assertTrue(before.stages.isEmpty())
        assertEquals(after, ReverseFlowGate.record(after, "apk_info"))
    }

    @Test
    fun `recordAll folds a batch`() {
        val state = ReverseFlowGate.recordAll(
            ReverseFlowGate.State(),
            listOf("apk_info", "run_shell", "frida_run"),
        )
        assertEquals(
            setOf(
                ReverseFlowGate.Stage.TRIAGE,
                ReverseFlowGate.Stage.ANALYZE,
                ReverseFlowGate.Stage.HOOK,
            ),
            state.stages,
        )
    }

    // ---- 提示推进 ----

    @Test
    fun `no hint before step two`() {
        val (hint, _) = ReverseFlowGate.advance(
            ReverseFlowGate.State(), step = 1, level = AgentLevel.REVERSE,
        )
        assertNull(hint)
    }

    @Test
    fun `triage hint comes first`() {
        val (hint, next) = ReverseFlowGate.advance(
            ReverseFlowGate.State(), step = 2, level = AgentLevel.REVERSE,
        )
        assertTrue(hint!!.contains("先取证"))
        assertEquals(1, next.nudges)
    }

    @Test
    fun `hints advance in order as stages complete`() {
        var state = ReverseFlowGate.record(ReverseFlowGate.State(), "apk_info")
        val (analyzeHint, s1) = ReverseFlowGate.advance(state, step = 3, level = AgentLevel.REVERSE)
        assertTrue(analyzeHint!!.contains("静态分析"))
        state = ReverseFlowGate.record(s1, "run_shell")

        val (hookHint, s2) = ReverseFlowGate.advance(state, step = 5, level = AgentLevel.REVERSE)
        assertTrue(hookHint!!.contains("frida_deploy"))
        state = ReverseFlowGate.record(s2, "frida_run")

        // 报告提示要到第 8 步才出现，前面不催。
        val (early, s3) = ReverseFlowGate.advance(state, step = 6, level = AgentLevel.REVERSE)
        assertNull(early)
        val (reportHint, _) = ReverseFlowGate.advance(s3, step = 8, level = AgentLevel.REVERSE)
        assertTrue(reportHint!!.contains("报告"))
    }

    @Test
    fun `hint count is capped`() {
        var state = ReverseFlowGate.State()
        var hints = 0
        repeat(10) { i ->
            val (hint, next) = ReverseFlowGate.advance(state, step = 2 + i, level = AgentLevel.REVERSE)
            if (hint != null) hints++
            state = next
        }
        assertEquals(ReverseFlowGate.MAX_NUDGES, hints)
    }

    @Test
    fun `non reverse level or small scope never nudges`() {
        val develop = ReverseFlowGate.advance(ReverseFlowGate.State(), 5, AgentLevel.DEVELOP).first
        assertNull(develop)
        val small = ReverseFlowGate.advance(
            ReverseFlowGate.State(), 9, AgentLevel.REVERSE, smallScope = true,
        ).first
        assertNull(small)
    }

    // ---- 收尾缺口 ----

    @Test
    fun `closing note requires enough steps and stages`() {
        assertNull(ReverseFlowGate.closingNote(ReverseFlowGate.State(), steps = 12))
        val thin = ReverseFlowGate.record(ReverseFlowGate.State(), "apk_info")
        assertNull(ReverseFlowGate.closingNote(thin, steps = 12))
        val two = ReverseFlowGate.record(thin, "run_shell")
        assertNull(ReverseFlowGate.closingNote(two, steps = 7))
        val note = ReverseFlowGate.closingNote(two, steps = 8)
        assertTrue(note != null)
        assertTrue(note!!.contains("动态验证"))
        assertTrue(note.contains("落盘报告"))
        assertFalse(note.contains("静态分析"))
    }

    @Test
    fun `no closing note when every stage seen`() {
        val full = ReverseFlowGate.recordAll(
            ReverseFlowGate.State(),
            listOf("apk_info", "run_shell", "frida_run", "write_file"),
        )
        assertNull(ReverseFlowGate.closingNote(full, steps = 20))
    }
}
