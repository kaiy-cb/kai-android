package com.mobileagent.data.settings

import com.mobileagent.llm.ProviderAuth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-11-15 审计 P0-2.2：保存前校验（测试连接不再落盘后，保存必须是唯一可信入口）。
 */
class ProviderFormValidationTest {

    private fun validate(
        providerId: String = "deepseek",
        authKind: ProviderAuth = ProviderAuth.API_KEY,
        baseUrl: String = "https://api.deepseek.com",
        model: String = "deepseek-chat",
        apiKeyInput: String = "sk-test",
        hasSavedKey: Boolean = false,
    ) = ProviderFormValidation.validate(
        providerId = providerId,
        authKind = authKind,
        baseUrl = baseUrl,
        model = model,
        apiKeyInput = apiKeyInput,
        hasSavedKey = hasSavedKey,
    )

    @Test
    fun `address is required`() {
        val reason = validate(baseUrl = "   ")
        assertTrue(reason!!.contains("接口地址"))
    }

    @Test
    fun `address must carry http scheme`() {
        val reason = validate(baseUrl = "api.deepseek.com")
        assertTrue(reason!!.contains("http://"))
    }

    @Test
    fun `model is required`() {
        val reason = validate(model = " ")
        assertTrue(reason!!.contains("模型名"))
    }

    @Test
    fun `cloud provider needs a key when none was saved`() {
        val reason = validate(apiKeyInput = "", hasSavedKey = false)
        assertTrue(reason!!.contains("API Key"))
    }

    @Test
    fun `saved key covers an empty input`() {
        assertNull(validate(apiKeyInput = "", hasSavedKey = true))
    }

    @Test
    fun `local endpoints may save without key`() {
        assertNull(validate(providerId = "ollama", baseUrl = "http://127.0.0.1:11434", apiKeyInput = ""))
        assertNull(validate(providerId = "custom", baseUrl = "http://192.168.1.9:8080", apiKeyInput = ""))
    }

    @Test
    fun `oauth providers do not need a key`() {
        assertNull(
            validate(
                providerId = "claude_code",
                authKind = ProviderAuth.CLAUDE_OAUTH,
                apiKeyInput = "",
            ),
        )
    }

    @Test
    fun `valid form passes`() {
        assertEquals(null, validate())
    }
}
