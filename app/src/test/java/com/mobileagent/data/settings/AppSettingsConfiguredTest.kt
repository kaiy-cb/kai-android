package com.mobileagent.data.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「已配置」判定必须认识订阅账号（2026-11-04 P2）。
 *
 * 用户用 Claude Code 订阅账号登录后没有 API Key；如果 configured 仍只看 hasApiKey，
 * 聊天页会一直弹"还没有配置 AI 服务"，登录白做。
 */
class AppSettingsConfiguredTest {

    @Test
    fun oauthAccountCountsAsConfigured() {
        val claude = AppSettings(
            providerId = "claude_code",
            baseUrl = "https://api.anthropic.com",
            model = "claude-sonnet-4-5",
            hasOauthAccount = true,
        )
        assertTrue("登录了订阅账号就算已配置", claude.configured)
        assertFalse("没登录、也没 Key → 未配置", claude.copy(hasOauthAccount = false).configured)
    }

    @Test
    fun normalProvidersStillRequireKeyOrEmptyKeyPreset() {
        val deepseek = AppSettings(
            providerId = "deepseek",
            baseUrl = "https://api.deepseek.com/v1",
            model = "deepseek-chat",
        )
        assertFalse(deepseek.configured)
        assertTrue(deepseek.copy(hasApiKey = true).configured)
        // Ollama/自定义本来就允许空 Key
        val ollama = AppSettings(
            providerId = "ollama",
            baseUrl = "http://192.168.1.2:11434/v1",
            model = "qwen3:8b",
        )
        assertTrue(ollama.configured)
        // 模型或地址为空时永远不算配置好
        assertFalse(claudeWithModelBlank().configured)
    }

    private fun claudeWithModelBlank() = AppSettings(
        providerId = "claude_code",
        baseUrl = "https://api.anthropic.com",
        model = "",
        hasOauthAccount = true,
    )
}
