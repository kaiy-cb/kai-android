package com.mobileagent.llm

import com.mobileagent.llm.responses.ResponsesMapper
import com.mobileagent.llm.responses.findFunctionCallIndex
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResponsesMapperTest {

    private val json = Json

    private val toolDef = LlmToolDef(
        name = "run_shell",
        description = "Run a shell command",
        parametersJson = JsonObject(mapOf("type" to JsonPrimitive("object"))),
    )

    @Test
    fun `request body maps roles to input items`() {
        val body = ResponsesMapper.buildRequestBody(
            model = "gpt-6.1",
            messages = listOf(
                LlmMessage(Role.SYSTEM, "你是助手"),
                LlmMessage(Role.USER, "你好"),
                LlmMessage(Role.ASSISTANT, "在的"),
            ),
            tools = emptyList(),
            stream = true,
            reasoningEffort = null,
        )
        val root = json.parseToJsonElement(body).jsonObject
        assertEquals("gpt-6.1", (root["model"] as JsonPrimitive).content)
        assertEquals(true, (root["stream"] as JsonPrimitive).content.toBooleanStrict())
        val input = root["input"]!!.jsonArray
        assertEquals("system", ((input[0] as JsonObject)["role"] as JsonPrimitive).content)
        assertEquals("user", ((input[1] as JsonObject)["role"] as JsonPrimitive).content)
        assertEquals("assistant", ((input[2] as JsonObject)["role"] as JsonPrimitive).content)
        // 未选择强度时不发送 reasoning 字段
        assertTrue(root["reasoning"] == null)
        assertTrue(root["tools"] == null)
    }

    @Test
    fun `tool calls expand into function_call items and results into outputs`() {
        val body = ResponsesMapper.buildRequestBody(
            model = "gpt-6.1",
            messages = listOf(
                LlmMessage(
                    Role.ASSISTANT,
                    content = "我看一下",
                    toolCalls = listOf(LlmToolCall("call_1", "run_shell", "{\"command\":\"ls\"}")),
                ),
                LlmMessage(Role.TOOL, "文件A\n文件B", toolCallId = "call_1", toolName = "run_shell"),
            ),
            tools = listOf(toolDef),
            stream = false,
            reasoningEffort = "high",
        )
        val root = json.parseToJsonElement(body).jsonObject
        val input = root["input"]!!.jsonArray
        // assistant 文本 + function_call + function_call_output = 3 个条目
        assertEquals(3, input.size)
        val call = input[1] as JsonObject
        assertEquals("function_call", (call["type"] as JsonPrimitive).content)
        assertEquals("call_1", (call["call_id"] as JsonPrimitive).content)
        assertEquals("run_shell", (call["name"] as JsonPrimitive).content)
        val output = input[2] as JsonObject
        assertEquals("function_call_output", (output["type"] as JsonPrimitive).content)
        assertEquals("call_1", (output["call_id"] as JsonPrimitive).content)
        // reasoning.effort
        assertEquals("high", (((root["reasoning"] as JsonObject)["effort"]) as JsonPrimitive).content)
        // 工具定义是扁平结构（不是 chat/completions 的 function 嵌套）
        val tool = (root["tools"] as JsonArray)[0] as JsonObject
        assertEquals("function", (tool["type"] as JsonPrimitive).content)
        assertEquals("run_shell", (tool["name"] as JsonPrimitive).content)
    }

    @Test
    fun `user message carries images as input_image parts`() {
        val body = ResponsesMapper.buildRequestBody(
            model = "gpt-6.1",
            messages = listOf(LlmMessage(Role.USER, "看这张图", imagesBase64 = listOf("abc123"))),
            tools = emptyList(),
            stream = false,
        )
        val content = ((json.parseToJsonElement(body).jsonObject)["input"]!!
            .jsonArray[0] as JsonObject)["content"]!! as JsonArray
        assertEquals("input_text", ((content[0] as JsonObject)["type"] as JsonPrimitive).content)
        assertEquals("input_image", ((content[1] as JsonObject)["type"] as JsonPrimitive).content)
        assertTrue(
            ((content[1] as JsonObject)["image_url"] as JsonPrimitive).content.startsWith("data:image/jpeg;base64,"),
        )
    }

    @Test
    fun `completed response object extracts text calls and usage`() {
        val payload = """
        {"type":"response.completed","response":{
          "status":"completed",
          "output":[
            {"type":"message","role":"assistant","content":[
              {"type":"output_text","text":"目录里有 3 个文件"}
            ]},
            {"type":"function_call","call_id":"call_9","name":"list_dir","arguments":"{\"path\":\"/sdcard\"}"}
          ],
          "usage":{"input_tokens":120,"output_tokens":45}
        }}
        """.trimIndent()
        val response = ResponsesMapper.completedResponse(json, payload)!!
        val extracted = ResponsesMapper.extractResponse(json, response)
        assertEquals("目录里有 3 个文件", extracted.fullText)
        assertEquals(1, extracted.toolCalls.size)
        assertEquals("call_9", extracted.toolCalls[0].id)
        assertEquals("list_dir", extracted.toolCalls[0].name)
        assertEquals(120, extracted.promptTokens)
        assertEquals(45, extracted.completionTokens)
    }

    @Test
    fun `event type extraction tolerates bad payloads`() {
        assertEquals("response.output_text.delta", ResponsesMapper.eventType("""{"type":"response.output_text.delta","delta":"hi"}"""))
        assertNull(ResponsesMapper.eventType("[DONE]"))
        assertNull(ResponsesMapper.eventType("not json"))
    }

    @Test
    fun `parallel function call argument deltas keep their call id`() {
        // This is a protocol fixture for the client state machine: item_id is the
        // stable key on response.function_call_arguments.delta events.
        val first = """{"type":"response.output_item.added","item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"one","arguments":""}}"""
        val second = """{"type":"response.output_item.added","item":{"type":"function_call","id":"fc_2","call_id":"call_2","name":"two","arguments":""}}"""
        val firstDelta = """{"type":"response.function_call_arguments.delta","item_id":"fc_1","delta":"{\\\"a\\\":1}"}"""
        val secondDelta = """{"type":"response.function_call_arguments.delta","item_id":"fc_2","delta":"{\\\"b\\\":2}"}"""
        assertEquals("response.output_item.added", ResponsesMapper.eventType(first))
        val firstRoot = Json.parseToJsonElement(firstDelta).jsonObject
        val secondRoot = Json.parseToJsonElement(secondDelta).jsonObject
        assertEquals(
            0,
            findFunctionCallIndex(mapOf("fc_1" to 0, "call_1" to 0, "fc_2" to 1, "call_2" to 1), 2, firstRoot, "call_2"),
        )
        assertEquals(
            1,
            findFunctionCallIndex(mapOf("fc_1" to 0, "call_1" to 0, "fc_2" to 1, "call_2" to 1), 2, secondRoot, "call_1"),
        )
    }

    // ---------- 2026-10 协议审计 P1-9：store=false 的推理链回放 ----------

    @Test
    fun `request asks for encrypted reasoning by default`() {
        val body = ResponsesMapper.buildRequestBody(
            model = "gpt-5",
            messages = listOf(LlmMessage(Role.USER, "hi")),
            tools = emptyList(),
            stream = true,
        )
        val include = json.parseToJsonElement(body).jsonObject["include"]!!.jsonArray
            .map { it.jsonPrimitive.content }
        assertTrue(include.contains("reasoning.encrypted_content"))
    }

    @Test
    fun `auxiliary request can skip encrypted reasoning`() {
        val body = ResponsesMapper.buildRequestBody(
            model = "gpt-5",
            messages = listOf(LlmMessage(Role.USER, "hi")),
            tools = emptyList(),
            stream = false,
            includeReasoning = false,
        )
        assertNull(json.parseToJsonElement(body).jsonObject["include"])
    }

    @Test
    fun `reasoning items replay before function call items`() {
        val state = """
            [{"type":"reasoning","id":"rs_1","encrypted_content":"ENC",
              "summary":[{"type":"summary_text","text":"想了"}]}]
        """.trimIndent()
        val body = ResponsesMapper.buildRequestBody(
            model = "gpt-5",
            messages = listOf(
                LlmMessage(Role.USER, "go"),
                LlmMessage(
                    Role.ASSISTANT,
                    null,
                    toolCalls = listOf(LlmToolCall("c1", "run_shell", "{}")),
                    providerState = state,
                ),
            ),
            tools = emptyList(),
            stream = true,
        )
        val input = json.parseToJsonElement(body).jsonObject["input"]!!.jsonArray
        // user / reasoning / function_call —— reasoning 必须在 function_call 之前
        assertEquals(3, input.size)
        assertEquals("reasoning", input[1].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("ENC", input[1].jsonObject["encrypted_content"]!!.jsonPrimitive.content)
        assertEquals("function_call", input[2].jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun `extract response captures encrypted reasoning for next round`() {
        val response = json.parseToJsonElement(
            """
            {"status":"completed","output":[
              {"type":"reasoning","id":"rs_1","encrypted_content":"ENC",
               "summary":[{"type":"summary_text","text":"想了"}]},
              {"type":"message","role":"assistant","content":[{"type":"output_text","text":"ok"}]}
            ]}
            """.trimIndent(),
        ).jsonObject
        val extracted = ResponsesMapper.extractResponse(json, response)
        assertTrue("必须带 encrypted_content", extracted.providerState!!.contains("ENC"))
        assertTrue("必须是 reasoning 条目", extracted.providerState!!.contains("reasoning"))
        assertEquals("想了", extracted.fullThinking)
    }
}
