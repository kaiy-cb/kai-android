package com.mobileagent.llm

import com.mobileagent.llm.gemini.GeminiMapper
import com.mobileagent.llm.openai.OpenAiMapper
import com.mobileagent.llm.responses.ResponsesMapper
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Wave2-A：请求带输出上限（max_tokens / max_completion_tokens / maxOutputTokens /
 * max_output_tokens），避免供应商默认值把长工具参数截断。
 */
class ModelOutputBudgetsTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `output budgets by family`() {
        assertEquals(8192, ModelCapabilities.maxOutputTokensFor("claude-sonnet-4-5"))
        assertEquals(16_384, ModelCapabilities.maxOutputTokensFor("gpt-5.2"))
        assertEquals(8192, ModelCapabilities.maxOutputTokensFor("deepseek-v4-pro"))
        assertEquals(4096, ModelCapabilities.maxOutputTokensFor("glm-5.3"))
        assertEquals(
            ModelCapabilities.DEFAULT_MAX_OUTPUT_TOKENS,
            ModelCapabilities.maxOutputTokensFor(""),
        )
    }

    @Test
    fun `openai max token field only for known families`() {
        assertEquals("max_completion_tokens", ModelCapabilities.openAiMaxTokensField("gpt-5.2"))
        assertEquals("max_completion_tokens", ModelCapabilities.openAiMaxTokensField("o3"))
        assertEquals("max_tokens", ModelCapabilities.openAiMaxTokensField("gpt-4o"))
        assertNull(
            "第三方兼容端点不主动发不认识的字段",
            ModelCapabilities.openAiMaxTokensField("deepseek-chat"),
        )
        assertNull(ModelCapabilities.openAiMaxTokensField("claude-sonnet-4-5"))
    }

    @Test
    fun `openai request carries max_completion_tokens for reasoning model`() {
        val body = OpenAiMapper.buildRequestBody(
            model = "gpt-5.2",
            messages = listOf(LlmMessage(Role.USER, "hi")),
            tools = emptyList(),
            stream = true,
            maxTokens = 4096,
        )
        val root = json.parseToJsonElement(body).jsonObject
        assertEquals(4096, root["max_completion_tokens"]?.jsonPrimitive?.intOrNull ?: -1)
        assertNull(root["max_tokens"])
    }

    @Test
    fun `third party request omits max token field`() {
        val body = OpenAiMapper.buildRequestBody(
            model = "deepseek-chat",
            messages = listOf(LlmMessage(Role.USER, "hi")),
            tools = emptyList(),
            stream = true,
            maxTokens = 4096,
        )
        val root = json.parseToJsonElement(body).jsonObject
        assertNull(root["max_tokens"])
        assertNull(root["max_completion_tokens"])
    }

    @Test
    fun `gemini request carries maxOutputTokens`() {
        val body = GeminiMapper.buildRequestBody(
            messages = listOf(LlmMessage(Role.USER, "hi")),
            tools = emptyList(),
            maxOutputTokens = 8192,
        )
        val config = json.parseToJsonElement(body).jsonObject["generationConfig"]!!.jsonObject
        assertEquals(8192, config["maxOutputTokens"]?.jsonPrimitive?.intOrNull ?: -1)
    }

    @Test
    fun `responses request carries max_output_tokens`() {
        val body = ResponsesMapper.buildRequestBody(
            model = "gpt-5.2",
            messages = listOf(LlmMessage(Role.USER, "hi")),
            tools = emptyList(),
            stream = true,
            maxOutputTokens = 16_384,
        )
        val root = json.parseToJsonElement(body).jsonObject
        assertEquals(16_384, root["max_output_tokens"]?.jsonPrimitive?.intOrNull ?: -1)
    }
}
