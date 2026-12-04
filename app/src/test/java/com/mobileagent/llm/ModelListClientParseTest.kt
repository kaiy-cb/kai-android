package com.mobileagent.llm

import com.mobileagent.llm.openai.OpenAiMapper
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelListClientParseTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `parses data array with extended fields`() {
        val body = """
            {"object":"list","data":[
              {"id":"deepseek-flash","object":"model","owned_by":"deepseek","name":"DeepSeek-V4.1-Flash",
               "context_window":1048576,"max_output_tokens":393216},
              {"id":"deepseek-v4-pro","object":"model","owned_by":"deepseek",
               "context_window":1048576,"max_output_tokens":393216}
            ]}
        """.trimIndent()
        val models = ModelListClient.parseModels(json, body)
        assertEquals(2, models.size)
        val flash = models.first { it.id == "deepseek-flash" }
        assertEquals("DeepSeek-V4.1-Flash", flash.displayName)
        assertEquals(1048576, flash.contextWindow)
        assertEquals(393216, flash.maxOutputTokens)
    }

    @Test
    fun `parses plain string array under models key`() {
        val body = """{"models":["glm-5.3","glm-4.6"]}"""
        val models = ModelListClient.parseModels(json, body)
        assertEquals(listOf("glm-5.3", "glm-4.6"), models.map { it.id })
    }

    @Test
    fun `marks non chat models`() {
        val body = """{"data":[{"id":"text-embedding-3-large"},{"id":"glm-5.3"}]}"""
        val models = ModelListClient.parseModels(json, body)
        assertTrue(models.first { it.id == "text-embedding-3-large" }.nonChat)
        assertTrue(!models.first { it.id == "glm-5.3" }.nonChat)
    }

    @Test
    fun `returns empty on malformed body`() {
        assertEquals(0, ModelListClient.parseModels(json, "not json").size)
        assertEquals(0, ModelListClient.parseModels(json, "{}").size)
    }

    @Test
    fun `deduplicates ids`() {
        val body = """{"data":[{"id":"a"},{"id":"a"}]}"""
        assertEquals(1, ModelListClient.parseModels(json, body).size)
    }

    @Test
    fun `non stream content extraction still works for models endpoint style errors`() {
        val msg = OpenAiMapper.extractErrorMessage("""{"error":{"message":"invalid api key"}}""")
        assertEquals("invalid api key", msg)
    }
}
