package com.mobileagent.data.repo

/**
 * 云端提示词门禁的初始状态（纯逻辑，可单测）。
 *
 * 规则：
 * - 云端完整正文可用 → 放行（用云端正文）；
 * - **没有配置后端**（开源版 BYOK 单机）→ 放行（SystemPrompt 用本地兜底正文），
 *   否则首次启动会一直停在"正在加载数据"，任务发不出去；
 * - 配置了后端但正文还没拉到 → 不放行（等同步，避免用错正文）；
 * - 验收模拟开关打开 → 强制不放行。
 */
internal object PromptGateState {

    fun ready(
        simulateNotReady: Boolean,
        cloudRulesUsable: Boolean,
        serverConfigured: Boolean,
    ): Boolean = when {
        simulateNotReady -> false
        cloudRulesUsable -> true
        else -> !serverConfigured
    }
}
