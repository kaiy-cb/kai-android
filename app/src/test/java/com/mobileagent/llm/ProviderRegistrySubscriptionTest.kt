package com.mobileagent.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 订阅套餐类供应商预设（2026-11-04 P1）。
 *
 * 用户拍板"尽可能支持所有 Agent 的订阅套餐"；第一批是**订阅即 API Key** 的那类
 * （OpenCode Go、GLM Coding Plan、Kimi Code）。这里钉死地址/协议/风险标记，
 * 避免以后有人手滑改错地址或把订阅标记去掉（UI 靠它显示"风险由用户承担"）。
 */
class ProviderRegistrySubscriptionTest {

    @Test
    fun subscriptionPresetsCarryOfficialEndpoints() {
        val expected = mapOf(
            "opencode_go" to "https://opencode.ai/inference/go/v1",
            "opencode_zen" to "https://opencode.ai/inference/v1",
            "glm_coding" to "https://open.bigmodel.cn/api/anthropic",
            "kimi_code" to "https://api.kimi.com/coding/",
        )
        expected.forEach { (id, baseUrl) ->
            val preset = ProviderRegistry.byId(id)
            assertEquals(id, preset.id)
            assertEquals(baseUrl, preset.baseUrl)
            assertTrue("$id 必须标记为订阅套餐（UI 显示风险由用户承担）", preset.subscription)
            assertTrue("$id 必须有 Key 申请入口", preset.consoleUrl.isNotBlank())
            assertTrue("$id 必须有文档入口", preset.docsUrl.isNotBlank())
            assertTrue("$id 必须有 Key 提示", preset.keyHint.isNotBlank())
        }
        // 智谱/Kimi 的订阅端点走 Anthropic 协议（官方文档写明 Anthropic 兼容）
        assertEquals(ProviderProtocol.ANTHROPIC, ProviderRegistry.byId("glm_coding").protocol)
        assertEquals(ProviderProtocol.ANTHROPIC, ProviderRegistry.byId("kimi_code").protocol)
        // OpenCode 是 OpenAI 兼容
        assertEquals(ProviderProtocol.OPENAI, ProviderRegistry.byId("opencode_go").protocol)
    }

    @Test
    fun customPresetStaysLastSoFallbackStillResolvesCustom() {
        // ProviderRegistry.byId() 对未知 id 回退 presets.last()；它必须是「自定义」，
        // 否则 custom_2/custom_3 这类多份自定义配置会被解析成别的预设。
        assertEquals("custom", ProviderRegistry.presets.last().id)
        assertTrue(ProviderRegistry.isCustomId("custom_2"))
        assertEquals("custom", ProviderRegistry.byId("custom_2").id)
    }

    @Test
    fun normalPresetsAreNotMarkedAsSubscription() {
        listOf("deepseek", "openai", "anthropic", "gemini", "custom").forEach { id ->
            assertFalse("$id 不是订阅套餐，不能显示风险提示", ProviderRegistry.byId(id).subscription)
        }
    }

    @Test
    fun claudeCodeIsOAuthSubscriptionPreset() {
        // 2026-11-04 P2：Claude Code 订阅账号是"登录型"，不是 API Key
        val preset = ProviderRegistry.byId("claude_code")
        assertEquals("claude_code", preset.id)
        assertTrue(preset.subscription)
        assertEquals(ProviderAuth.CLAUDE_OAUTH, preset.authKind)
        assertEquals(ProviderProtocol.ANTHROPIC, preset.protocol)
        assertEquals("https://api.anthropic.com", preset.baseUrl)
        assertFalse("订阅账号不拉模型列表（OAuth 端点不支持）", preset.supportsModelList)
        // 普通 Anthropic 预设仍是 API Key 方式，两者不能混淆
        assertEquals(ProviderAuth.API_KEY, ProviderRegistry.byId("anthropic").authKind)
        assertEquals(ProviderAuth.API_KEY, ProviderRegistry.byId("deepseek").authKind)
    }

    @Test
    fun chatGptCodexIsOAuthDeviceLoginPreset() {
        // 2026-11-04 P2：ChatGPT/Codex 订阅账号走设备码登录 + Codex 后端（Responses 协议）
        val preset = ProviderRegistry.byId("chatgpt_codex")
        assertEquals("chatgpt_codex", preset.id)
        assertTrue(preset.subscription)
        assertEquals(ProviderAuth.CHATGPT_OAUTH, preset.authKind)
        assertEquals(ProviderProtocol.OPENAI_RESPONSES, preset.protocol)
        assertTrue(preset.baseUrl, preset.baseUrl.contains("chatgpt.com/backend-api/codex"))
        assertFalse(preset.supportsModelList)
        assertTrue(preset.docsUrl.isNotBlank())
        assertTrue(preset.keyHint.contains("订阅"))
        // 普通 OpenAI 预设仍是 API Key 方式
        assertEquals(ProviderAuth.API_KEY, ProviderRegistry.byId("openai").authKind)
    }

    @Test
    fun copilotIsOAuthDeviceLoginPreset() {
        // 2026-11-04 P2：GitHub Copilot 订阅账号走 GitHub 设备码登录 + api.githubcopilot.com
        val preset = ProviderRegistry.byId("copilot")
        assertEquals("copilot", preset.id)
        assertTrue(preset.subscription)
        assertEquals(ProviderAuth.COPILOT_OAUTH, preset.authKind)
        assertEquals(ProviderProtocol.OPENAI, preset.protocol)
        assertEquals("https://api.githubcopilot.com", preset.baseUrl)
        assertFalse(preset.supportsModelList)
        assertTrue(preset.keyHint.contains("Copilot"))
    }

    @Test
    fun geminiCliIsOAuthSubscriptionPreset() {
        // 2026-11-04 P2：Gemini CLI 订阅账号走 Google OAuth + Code Assist 包装协议
        val preset = ProviderRegistry.byId("gemini_cli")
        assertEquals("gemini_cli", preset.id)
        assertTrue(preset.subscription)
        assertEquals(ProviderAuth.GEMINI_OAUTH, preset.authKind)
        assertEquals(ProviderProtocol.GEMINI_CODE_ASSIST, preset.protocol)
        assertTrue(preset.baseUrl, preset.baseUrl.contains("cloudcode-pa.googleapis.com"))
        assertFalse(preset.supportsModelList)
    }
}
