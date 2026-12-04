package com.mobileagent.llm

import com.mobileagent.llm.gemini.GeminiMapper
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiMapperTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `system becomes systemInstruction`() {
        val body = GeminiMapper.buildRequestBody(
            messages = listOf(
                LlmMessage(Role.SYSTEM, "be nice"),
                LlmMessage(Role.USER, "hi"),
            ),
            tools = emptyList(),
        )
        val root = json.parseToJsonElement(body).jsonObject
        val sysText = root["systemInstruction"]!!.jsonObject["parts"]!!.jsonArray[0]
            .jsonObject["text"]?.jsonPrimitive?.content
        assertEquals("be nice", sysText)
        val contents = root["contents"]!!.jsonArray
        assertEquals(1, contents.size)
        assertEquals("user", contents[0].jsonObject["role"]?.jsonPrimitive?.content)
    }

    @Test
    fun `assistant becomes model role with functionCall`() {
        val body = GeminiMapper.buildRequestBody(
            messages = listOf(
                LlmMessage(
                    Role.ASSISTANT,
                    "calling",
                    toolCalls = listOf(LlmToolCall("id1", "list_dir", """{"path":"/sdcard"}""")),
                ),
            ),
            tools = emptyList(),
        )
        val modelMsg = json.parseToJsonElement(body).jsonObject["contents"]!!.jsonArray[0].jsonObject
        assertEquals("model", modelMsg["role"]?.jsonPrimitive?.content)
        val parts = modelMsg["parts"]!!.jsonArray
        val fc = parts[1].jsonObject["functionCall"]!!.jsonObject
        assertEquals("list_dir", fc["name"]?.jsonPrimitive?.content)
        assertEquals("/sdcard", fc["args"]!!.jsonObject["path"]?.jsonPrimitive?.content)
    }

    @Test
    fun `tool result becomes functionResponse with tool name`() {
        val body = GeminiMapper.buildRequestBody(
            messages = listOf(
                LlmMessage(Role.TOOL, "dir listing", toolCallId = "id1", toolName = "list_dir"),
            ),
            tools = emptyList(),
        )
        val userMsg = json.parseToJsonElement(body).jsonObject["contents"]!!.jsonArray[0].jsonObject
        assertEquals("user", userMsg["role"]?.jsonPrimitive?.content)
        val fr = userMsg["parts"]!!.jsonArray[0].jsonObject["functionResponse"]!!.jsonObject
        assertEquals("list_dir", fr["name"]?.jsonPrimitive?.content)
        assertEquals("dir listing", fr["response"]!!.jsonObject["result"]?.jsonPrimitive?.content)
    }

    @Test
    fun `images become inlineData parts`() {
        val body = GeminiMapper.buildRequestBody(
            messages = listOf(LlmMessage(Role.USER, "看图", imagesBase64 = listOf("BBBB"))),
            tools = emptyList(),
        )
        val parts = json.parseToJsonElement(body).jsonObject["contents"]!!.jsonArray[0]
            .jsonObject["parts"]!!.jsonArray
        assertEquals("image/jpeg", parts[0].jsonObject["inlineData"]!!.jsonObject["mimeType"]?.jsonPrimitive?.content)
        assertEquals("BBBB", parts[0].jsonObject["inlineData"]!!.jsonObject["data"]?.jsonPrimitive?.content)
    }

    @Test
    fun `tools use functionDeclarations with sanitized schema`() {
        val schema = buildJsonObject {
            put("type", "object")
            put("additionalProperties", true) // 应被过滤
            putJsonObject("properties") {
                putJsonObject("path") { put("type", "string") }
            }
        }
        val body = GeminiMapper.buildRequestBody(
            messages = listOf(LlmMessage(Role.USER, "x")),
            tools = listOf(LlmToolDef("list_dir", "List", schema)),
        )
        val decl = json.parseToJsonElement(body).jsonObject["tools"]!!.jsonArray[0]
            .jsonObject["functionDeclarations"]!!.jsonArray[0].jsonObject
        assertEquals("list_dir", decl["name"]?.jsonPrimitive?.content)
        val params = decl["parameters"]!!.jsonObject
        assertTrue(!params.containsKey("additionalProperties"))
        assertEquals("object", params["type"]?.jsonPrimitive?.content)
    }

    @Test
    fun `extract error message`() {
        val msg = GeminiMapper.extractError("""{"error":{"code":400,"message":"API key not valid"}}""")
        assertEquals("API key not valid", msg)
    }

    @Test
    fun `extract non stream text`() {
        val text = GeminiMapper.extractNonStreamText(
            """{"candidates":[{"content":{"parts":[{"text":"你好"},{"text":"世界"}]}}]}""",
        )
        assertEquals("你好世界", text)
    }

    @Test
    fun `function call replays thought signature for gemini 3 tool loops`() {
        // Gemini 3 要求把上一轮的 thoughtSignature 原样带回 functionCall，否则 400（协议审计 P0-2）
        val body = GeminiMapper.buildRequestBody(
            messages = listOf(
                LlmMessage(
                    Role.ASSISTANT,
                    null,
                    toolCalls = listOf(
                        LlmToolCall("id1", "tap", """{"x":1}""", thoughtSignature = "sig-abc"),
                    ),
                ),
            ),
            tools = emptyList(),
        )
        val part = json.parseToJsonElement(body).jsonObject["contents"]!!.jsonArray[0]
            .jsonObject["parts"]!!.jsonArray[0].jsonObject
        assertEquals("sig-abc", part["thoughtSignature"]?.jsonPrimitive?.content)
    }

    @Test
    fun `consecutive tool results merge into one user message`() {
        // Gemini 要求 functionResponse 数量与 functionCall 对齐；多个工具结果若拆成多条 user
        // 会被部分版本判为 400（协议审计 P2-1）。
        val body = GeminiMapper.buildRequestBody(
            messages = listOf(
                LlmMessage(
                    Role.ASSISTANT,
                    null,
                    toolCalls = listOf(
                        LlmToolCall("t1", "read_file", "{}"),
                        LlmToolCall("t2", "list_dir", "{}"),
                    ),
                ),
                LlmMessage(Role.TOOL, "内容1", toolCallId = "t1", toolName = "read_file"),
                LlmMessage(Role.TOOL, "内容2", toolCallId = "t2", toolName = "list_dir"),
            ),
            tools = emptyList(),
        )
        val contents = json.parseToJsonElement(body).jsonObject["contents"]!!.jsonArray
        assertEquals(2, contents.size)
        val toolMsg = contents[1].jsonObject
        assertEquals("user", toolMsg["role"]?.jsonPrimitive?.content)
        val parts = toolMsg["parts"]!!.jsonArray
        assertEquals(2, parts.size)
        assertEquals(
            "read_file",
            parts[0].jsonObject["functionResponse"]!!.jsonObject["name"]?.jsonPrimitive?.content,
        )
        assertEquals(
            "list_dir",
            parts[1].jsonObject["functionResponse"]!!.jsonObject["name"]?.jsonPrimitive?.content,
        )
    }
}
