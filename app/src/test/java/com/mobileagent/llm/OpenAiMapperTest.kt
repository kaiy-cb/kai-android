package com.mobileagent.llm

import com.mobileagent.llm.openai.OpenAiMapper
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test

class OpenAiMapperTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `assistant tool call message maps to tool_calls array`() {
        val message = LlmMessage(
            role = Role.ASSISTANT,
            content = null,
            toolCalls = listOf(LlmToolCall("call_1", "tap", """{"element_id":3}""")),
        )
        val obj = OpenAiMapper.mapMessage(message)
        assertEquals("assistant", obj["role"]?.jsonPrimitive?.content)
        assertEquals("", obj["content"]?.jsonPrimitive?.content)
        val call = obj["tool_calls"]!!.jsonArray.first().jsonObject
        assertEquals("call_1", call["id"]?.jsonPrimitive?.content)
        assertEquals("function", call["type"]?.jsonPrimitive?.content)
        val function = call["function"]!!.jsonObject
        assertEquals("tap", function["name"]?.jsonPrimitive?.content)
        assertEquals("""{"element_id":3}""", function["arguments"]?.jsonPrimitive?.content)
    }

    @Test
    fun `tool result message maps to role tool with call id`() {
        val obj = OpenAiMapper.mapMessage(LlmMessage(Role.TOOL, "done", toolCallId = "call_9"))
        assertEquals("tool", obj["role"]?.jsonPrimitive?.content)
        assertEquals("call_9", obj["tool_call_id"]?.jsonPrimitive?.content)
        assertEquals("done", obj["content"]?.jsonPrimitive?.content)
    }

    @Test
    fun `image message maps to content parts array`() {
        val obj = OpenAiMapper.mapMessage(LlmMessage(Role.USER, "看这个", imagesBase64 = listOf("AAAA")))
        val parts = obj["content"]!!.jsonArray
        assertEquals(2, parts.size)
        assertEquals("text", parts[0].jsonObject["type"]?.jsonPrimitive?.content)
        val url = parts[1].jsonObject["image_url"]!!.jsonObject["url"]?.jsonPrimitive?.content
        assertEquals("data:image/jpeg;base64,AAAA", url)
    }

    @Test
    fun `request body wraps tool definitions as functions`() {
        val body = OpenAiMapper.buildRequestBody(
            model = "deepseek-chat",
            messages = listOf(LlmMessage(Role.USER, "hi")),
            tools = listOf(
                LlmToolDef("tap", "Tap something", buildJsonObject { put("type", "object") }),
            ),
            stream = true,
        )
        val root = json.parseToJsonElement(body).jsonObject
        assertEquals("deepseek-chat", root["model"]?.jsonPrimitive?.content)
        assertEquals("true", root["stream"]?.jsonPrimitive?.content)
        assertEquals("auto", root["tool_choice"]?.jsonPrimitive?.content)
        val tool = root["tools"]!!.jsonArray.first().jsonObject
        assertEquals("function", tool["type"]?.jsonPrimitive?.content)
        assertEquals("tap", tool["function"]!!.jsonObject["name"]?.jsonPrimitive?.content)
    }

    @Test
    fun `request body omits tools when none provided`() {
        val body = OpenAiMapper.buildRequestBody(
            model = "m",
            messages = listOf(LlmMessage(Role.USER, "hi")),
            tools = emptyList(),
            stream = false,
        )
        val root = json.parseToJsonElement(body).jsonObject
        assertEquals(null, root["tools"])
        assertEquals("false", root["stream"]?.jsonPrimitive?.content)
    }

    @Test
    fun `extract error message handles openai error shape`() {
        val text = OpenAiMapper.extractErrorMessage("""{"error":{"message":"Invalid API key","type":"auth"}}""")
        assertEquals("Invalid API key", text)
    }

    @Test
    fun `extract error message falls back to raw body`() {
        assertEquals("boom", OpenAiMapper.extractErrorMessage("boom"))
    }

    @Test
    fun `extract non stream content reads first choice`() {
        val content = OpenAiMapper.extractNonStreamContent(
            json,
            """{"choices":[{"message":{"role":"assistant","content":"你好"}}]}""",
        )
        assertEquals("你好", content)
    }

    @Test
    fun `streaming requests ask for usage by default`() {
        // OpenAI 官方流式默认不返回 usage，必须显式 include_usage（协议审计 P1-1）
        val body = OpenAiMapper.buildRequestBody(
            model = "m",
            messages = listOf(LlmMessage(Role.USER, "hi")),
            tools = emptyList(),
            stream = true,
        )
        val options = json.parseToJsonElement(body).jsonObject["stream_options"]?.jsonObject
        assertEquals("true", options?.get("include_usage")?.jsonPrimitive?.content)
    }

    @Test
    fun `usage option can be disabled for strict compatible gateways`() {
        val body = OpenAiMapper.buildRequestBody(
            model = "m",
            messages = listOf(LlmMessage(Role.USER, "hi")),
            tools = emptyList(),
            stream = true,
            includeUsage = false,
        )
        assertEquals(null, json.parseToJsonElement(body).jsonObject["stream_options"])
    }
}
