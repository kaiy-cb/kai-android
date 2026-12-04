package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 空答复补交 + 最终答复取值（2026-11-06 真机 A/B 修复）。
 *
 * 背景：四档 A/B 的 dice.html 任务里，快速/标准两档的模型最后一步只输出内部思考、
 * 没有正文也没有工具调用。旧逻辑把更早的一句进度话当成最终答复（界面显示「已完成」，
 * 用户却拿不到结果/路径/验证说明）。这里锁住两条纯逻辑：
 * 1) 空正文才补交，且最多 2 次（防死循环）；
 * 2) 最后一步为空时，最终答复必须带「没有生成最终答复」的明确标注，不能静默冒充。
 */
class AgentLoopEmptyAnswerTest {

    @Test
    fun nudgesWhenCurrentStepHasNoVisibleText() {
        assertTrue(AgentLoop.shouldNudgeEmptyAnswer("", 0))
        assertTrue(AgentLoop.shouldNudgeEmptyAnswer("   \n\t ", 1))
    }

    @Test
    fun doesNotNudgeWhenModelAlreadyAnswered() {
        assertFalse(AgentLoop.shouldNudgeEmptyAnswer("Done. File at /sdcard/x.html", 0))
        assertFalse(AgentLoop.shouldNudgeEmptyAnswer("已完成，见上方证据", 1))
    }

    @Test
    fun stopsNudgingAfterLimit() {
        assertFalse(
            AgentLoop.shouldNudgeEmptyAnswer("", AgentLoop.MAX_EMPTY_ANSWER_NUDGES),
        )
        assertFalse(
            AgentLoop.shouldNudgeEmptyAnswer("", AgentLoop.MAX_EMPTY_ANSWER_NUDGES + 5),
        )
    }

    @Test
    fun finalAnswerUsesLastStepTextWhenPresent() {
        assertEquals(
            "交付物：/sdcard/dice.html，验证通过。",
            AgentLoop.composeFinalAnswer("交付物：/sdcard/dice.html，验证通过。", "正在写文件…"),
        )
    }

    @Test
    fun finalAnswerIsNotAnEarlierProgressLineWhenLastStepIsEmpty() {
        val composed = AgentLoop.composeFinalAnswer("", "I'll build the app, then verify it.")
        // 过程摘要可以保留，但必须明确标注"没有最终答复"，不能把进度句冒充成结论。
        assertTrue(composed.startsWith("I'll build the app, then verify it."))
        assertTrue(composed.contains(AgentLoop.EMPTY_FINAL_NOTICE))
    }

    @Test
    fun finalAnswerFallsBackToNoticeOnlyWhenNothingWasEverSaid() {
        assertEquals(AgentLoop.EMPTY_FINAL_NOTICE, AgentLoop.composeFinalAnswer("", null))
        assertEquals(AgentLoop.EMPTY_FINAL_NOTICE, AgentLoop.composeFinalAnswer("  ", "  "))
    }
}
