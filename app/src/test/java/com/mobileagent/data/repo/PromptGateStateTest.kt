package com.mobileagent.data.repo

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 提示词门禁初始状态的行为契约。
 *
 * 背景：云端完整系统提示词是可下发内容；开源版没有后端时必须回退到本地兜底正文，
 * 否则首次启动会一直停在"正在加载数据"、任务发不出去。
 */
class PromptGateStateTest {

    @Test
    fun `未配置后端时用本地兜底也要放行`() {
        assertTrue(
            PromptGateState.ready(
                simulateNotReady = false,
                cloudRulesUsable = false,
                serverConfigured = false,
            ),
        )
    }

    @Test
    fun `云端正文可用时放行`() {
        assertTrue(
            PromptGateState.ready(
                simulateNotReady = false,
                cloudRulesUsable = true,
                serverConfigured = true,
            ),
        )
    }

    @Test
    fun `配置了后端但正文还没拉到时不放行`() {
        assertFalse(
            PromptGateState.ready(
                simulateNotReady = false,
                cloudRulesUsable = false,
                serverConfigured = true,
            ),
        )
    }

    @Test
    fun `验收模拟开关强制不放行`() {
        assertFalse(PromptGateState.ready(true, true, true))
        assertFalse(PromptGateState.ready(true, false, false))
    }
}
