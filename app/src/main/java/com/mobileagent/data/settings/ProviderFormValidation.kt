package com.mobileagent.data.settings

import com.mobileagent.llm.ProviderAuth

/**
 * 模型配置「保存」前的校验（纯逻辑，单测覆盖）。
 *
 * 2026-11-15 审计 P0-2.2：设置页以前点「测试连接」就会先落盘，地址或 Key 填错时
 * 会把已保存的好配置覆盖掉；而且保存本身不做任何校验，坏配置能直接写进 DataStore。
 * 现在：测试只组草稿配置（[SettingsRepository.LlmDraft]），保存才落盘，且保存前走这里。
 */
object ProviderFormValidation {

    /** 本地/自建端点通常不需要 Key（Ollama、LM Studio 等），这两类允许留空。 */
    private val keyOptionalProviderIds = setOf("ollama", "custom")

    /**
     * @return null = 可以保存；否则返回给用户看的一句话原因（具体可操作，不解释内部机制）。
     */
    fun validate(
        providerId: String,
        authKind: ProviderAuth,
        baseUrl: String,
        model: String,
        apiKeyInput: String,
        hasSavedKey: Boolean,
    ): String? {
        val url = baseUrl.trim()
        if (url.isBlank()) return "先填接口地址，再点保存"
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return "接口地址要以 http:// 或 https:// 开头"
        }
        if (model.isBlank()) return "先填模型名，再点保存"
        // 订阅账号登录的供应商不需要 Key（凭证由账号登录管理）。
        if (authKind != ProviderAuth.API_KEY) return null
        if (providerId in keyOptionalProviderIds) return null
        if (!hasSavedKey && apiKeyInput.isBlank()) return "先填 API Key，再点保存"
        return null
    }
}
