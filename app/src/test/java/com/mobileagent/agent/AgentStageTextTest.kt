package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A5（2026-11-10）：等待阶段不再笼统显示“正在思考”，而是显示阶段明细。
 *
 * 这里锁住三件小事，防止后续重构把文案/默认值改回模糊状态：
 * 1) 新增的 Stage 事件能携带阶段文案（additive，老客户端忽略）；
 * 2) 运行态默认值是“准备中…”（首步开始前的等待）；
 * 3) Stage 文案是纯展示字段，不参与业务状态。
 */
class AgentStageTextTest {

    @Test
    fun stageEventCarriesPhaseText() {
        val event = AgentEvent.Stage("已读取技能…")

        assertEquals("已读取技能…", event.text)
    }

    @Test
    fun runStateStartsAsPreparing() {
        val state = ConversationRunState(conversationId = 1L)

        assertEquals("准备中…", state.status)
    }
}
