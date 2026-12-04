package com.mobileagent.llm

import com.mobileagent.llm.anthropic.AnthropicMapper
import com.mobileagent.llm.anthropic.AnthropicStreamAccumulator
import com.mobileagent.llm.anthropic.anthropicMessagesUrl
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnthropicMapperTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `system goes to top level and messages exclude it`() {
        val body = AnthropicMapper.buildRequestBody(
            model = "claude-sonnet-4-5",
            messages = listOf(
                LlmMessage(Role.SYSTEM, "you are helpful"),
                LlmMessage(Role.USER, "hi"),
            ),
            tools = emptyList(),
            stream = true,
        )
        val root = json.parseToJsonElement(body).jsonObject
        // 2026-10：system 改成 blocks 数组以挂 cache_control 断点（显式 prompt caching）
        val sysBlocks = root["system"]!!.jsonArray
        assertEquals("you are helpful", sysBlocks[0].jsonObject["text"]?.jsonPrimitive?.content)
        assertEquals(
            "ephemeral",
            sysBlocks[0].jsonObject["cache_control"]?.jsonObject?.get("type")?.jsonPrimitive?.content,
        )
        assertEquals("claude-sonnet-4-5", root["model"]?.jsonPrimitive?.content)
        assertEquals("true", root["stream"]?.jsonPrimitive?.content)
        val messages = root["messages"]!!.jsonArray
        assertEquals(1, messages.size)
        assertEquals("user", messages[0].jsonObject["role"]?.jsonPrimitive?.content)
    }

    @Test
    fun `tool result messages merge into single user message`() {
        val body = AnthropicMapper.buildRequestBody(
            model = "m",
            messages = listOf(
                LlmMessage(Role.USER, "do it"),
                LlmMessage(
                    Role.ASSISTANT,
                    null,
                    toolCalls = listOf(
                        LlmToolCall("t1", "list_dir", """{"path":"/sdcard"}"""),
                        LlmToolCall("t2", "wait", "{}"),
                    ),
                ),
                LlmMessage(Role.TOOL, "result1", toolCallId = "t1", toolName = "list_dir"),
                LlmMessage(Role.TOOL, "result2", toolCallId = "t2", toolName = "wait"),
            ),
            tools = emptyList(),
            stream = true,
        )
        val messages = json.parseToJsonElement(body).jsonObject["messages"]!!.jsonArray
        // user / assistant / user(tool_result ×2 合并)
        assertEquals(3, messages.size)
        val toolMsg = messages[2].jsonObject
        assertEquals("user", toolMsg["role"]?.jsonPrimitive?.content)
        val blocks = toolMsg["content"]!!.jsonArray
        assertEquals(2, blocks.size)
        assertEquals("tool_result", blocks[0].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("t1", blocks[0].jsonObject["tool_use_id"]?.jsonPrimitive?.content)
    }

    @Test
    fun `assistant tool calls become tool_use blocks with parsed input`() {
        val obj = AnthropicMapper.buildRequestBody(
            model = "m",
            messages = listOf(
                LlmMessage(
                    Role.ASSISTANT,
                    "thinking",
                    toolCalls = listOf(LlmToolCall("t1", "tap", """{"element_id":3}""")),
                ),
            ),
            tools = emptyList(),
            stream = true,
        )
        val blocks = json.parseToJsonElement(obj).jsonObject["messages"]!!.jsonArray[0]
            .jsonObject["content"]!!.jsonArray
        assertEquals("text", blocks[0].jsonObject["type"]?.jsonPrimitive?.content)
        val toolUse = blocks[1].jsonObject
        assertEquals("tool_use", toolUse["type"]?.jsonPrimitive?.content)
        assertEquals("tap", toolUse["name"]?.jsonPrimitive?.content)
        assertEquals("3", toolUse["input"]!!.jsonObject["element_id"]?.jsonPrimitive?.content)
    }

    @Test
    fun `tools use input_schema key`() {
        val body = AnthropicMapper.buildRequestBody(
            model = "m",
            messages = listOf(LlmMessage(Role.USER, "x")),
            tools = listOf(LlmToolDef("tap", "Tap", buildJsonObject { put("type", "object") })),
            stream = true,
        )
        val tool = json.parseToJsonElement(body).jsonObject["tools"]!!.jsonArray[0].jsonObject
        assertEquals("tap", tool["name"]?.jsonPrimitive?.content)
        assertTrue(tool.containsKey("input_schema"))
        assertTrue(!tool.containsKey("parameters"))
    }

    @Test
    fun `image messages become base64 image blocks`() {
        val body = AnthropicMapper.buildRequestBody(
            model = "m",
            messages = listOf(LlmMessage(Role.USER, "看图", imagesBase64 = listOf("AAAA"))),
            tools = emptyList(),
            stream = true,
        )
        val blocks = json.parseToJsonElement(body).jsonObject["messages"]!!.jsonArray[0]
            .jsonObject["content"]!!.jsonArray
        assertEquals("image", blocks[0].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals(
            "AAAA",
            blocks[0].jsonObject["source"]!!.jsonObject["data"]?.jsonPrimitive?.content,
        )
        assertEquals("text", blocks[1].jsonObject["type"]?.jsonPrimitive?.content)
    }

    @Test
    fun `extract error message from anthropic error shape`() {
        val msg = AnthropicMapper.extractError("""{"type":"error","error":{"type":"invalid_request_error","message":"max_tokens required"}}""")
        assertEquals("max_tokens required", msg)
    }

    @Test
    fun `thinking blocks are replayed before text and tool_use when thinking enabled`() {
        // 官方硬约束：开扩展思考 + 工具调用时，下一轮必须原样回传 thinking 块（含 signature），
        // 否则 400（2026-10 协议审计 P0-1）。这个用例钉住顺序：thinking → text → tool_use。
        val state = """[{"type":"thinking","thinking":"先看界面","signature":"sig-1"}]"""
        val body = AnthropicMapper.buildRequestBody(
            model = "m",
            messages = listOf(
                LlmMessage(Role.USER, "go"),
                LlmMessage(
                    Role.ASSISTANT,
                    "我来点一下",
                    toolCalls = listOf(LlmToolCall("t1", "tap", """{"x":1}""")),
                    providerState = state,
                ),
            ),
            tools = emptyList(),
            stream = true,
            thinkingBudget = 2048,
        )
        val blocks = json.parseToJsonElement(body).jsonObject["messages"]!!.jsonArray[1]
            .jsonObject["content"]!!.jsonArray
        assertEquals("thinking", blocks[0].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("先看界面", blocks[0].jsonObject["thinking"]?.jsonPrimitive?.content)
        assertEquals("sig-1", blocks[0].jsonObject["signature"]?.jsonPrimitive?.content)
        assertEquals("text", blocks[1].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("tool_use", blocks[2].jsonObject["type"]?.jsonPrimitive?.content)
    }

    @Test
    fun `thinking is disabled when history has tool calls without saved state`() {
        // 老数据/云恢复的会话没有 thinking 块：与其发出去被 400，不如这一轮关掉思考。
        val body = AnthropicMapper.buildRequestBody(
            model = "m",
            messages = listOf(
                LlmMessage(Role.USER, "go"),
                LlmMessage(Role.ASSISTANT, "ok", toolCalls = listOf(LlmToolCall("t1", "tap", "{}"))),
            ),
            tools = emptyList(),
            stream = true,
            thinkingBudget = 2048,
        )
        val root = json.parseToJsonElement(body).jsonObject
        assertEquals(null, root["thinking"])
    }

    // ---------- Wave2-A：相邻同角色消息合并（修 user→user 400） ----------

    @Test
    fun `consecutive user messages are merged into one`() {
        // 真机触发路径：任务开始前用户消息已落库（history 最后一条是 user），
        // AgentLoop 又把「复用确认」作为一条额外 user 追加在末尾 → 连续 user。
        // Anthropic 要求角色严格交替，不合并就 400。
        val body = AnthropicMapper.buildRequestBody(
            model = "m",
            messages = listOf(
                LlmMessage(Role.USER, "把上次那个逆向任务再做一遍"),
                LlmMessage(Role.USER, "【复用确认】客户端已问过用户，用户选择：重新做"),
            ),
            tools = emptyList(),
            stream = true,
        )
        val messages = json.parseToJsonElement(body).jsonObject["messages"]!!.jsonArray
        assertEquals(1, messages.size)
        val blocks = messages[0].jsonObject["content"]!!.jsonArray
        assertEquals(2, blocks.size)
        assertEquals(
            "把上次那个逆向任务再做一遍",
            blocks[0].jsonObject["text"]?.jsonPrimitive?.content,
        )
        assertTrue(
            blocks[1].jsonObject["text"]?.jsonPrimitive?.content!!.contains("复用确认"),
        )
    }

    @Test
    fun `consecutive assistant messages are merged into one`() {
        val body = AnthropicMapper.buildRequestBody(
            model = "m",
            messages = listOf(
                LlmMessage(Role.USER, "go"),
                LlmMessage(Role.ASSISTANT, "第一段"),
                LlmMessage(Role.ASSISTANT, "第二段"),
            ),
            tools = emptyList(),
            stream = true,
        )
        val messages = json.parseToJsonElement(body).jsonObject["messages"]!!.jsonArray
        assertEquals(2, messages.size)
        val blocks = messages[1].jsonObject["content"]!!.jsonArray
        assertEquals(2, blocks.size)
        assertEquals("assistant", messages[1].jsonObject["role"]?.jsonPrimitive?.content)
    }

    @Test
    fun `user after tool results merges instead of creating second user`() {
        // 崩溃取证等"额外 user 消息"会落在 tool_result(user) 之后：必须合并，不能连续 user
        val body = AnthropicMapper.buildRequestBody(
            model = "m",
            messages = listOf(
                LlmMessage(Role.USER, "do it"),
                LlmMessage(
                    Role.ASSISTANT,
                    null,
                    toolCalls = listOf(LlmToolCall("t1", "run_shell", "{}")),
                ),
                LlmMessage(Role.TOOL, "exit=0", toolCallId = "t1", toolName = "run_shell"),
                LlmMessage(Role.USER, "自动崩溃取证：目标进程已消失"),
            ),
            tools = emptyList(),
            stream = true,
        )
        val messages = json.parseToJsonElement(body).jsonObject["messages"]!!.jsonArray
        assertEquals(3, messages.size)
        val last = messages[2].jsonObject
        assertEquals("user", last["role"]?.jsonPrimitive?.content)
        val blocks = last["content"]!!.jsonArray
        assertEquals(2, blocks.size)
        assertEquals("tool_result", blocks[0].jsonObject["type"]?.jsonPrimitive?.content)
        assertTrue(blocks[1].jsonObject["text"]?.jsonPrimitive?.content!!.contains("崩溃取证"))
    }
}

class AnthropicStreamAccumulatorTest {

    private fun accumulator() = AnthropicStreamAccumulator(Json { ignoreUnknownKeys = true })

    @Test
    fun `accumulates text deltas`() {
        val acc = accumulator()
        acc.onEvent("""{"type":"message_start","message":{"usage":{"input_tokens":10}}}""")
        assertEquals(
            "Hel",
            acc.onEvent("""{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hel"}}"""),
        )
        assertEquals(
            "lo",
            acc.onEvent("""{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"lo"}}"""),
        )
        acc.onEvent("""{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":5}}""")
        val done = acc.build()
        assertEquals("Hello", done.fullText)
        assertEquals("end_turn", done.finishReason)
        assertEquals(10, done.promptTokens ?: -1)
        assertEquals(5, done.completionTokens ?: -1)
        assertTrue(done.toolCalls.isEmpty())
    }

    @Test
    fun `emits thinking deltas while accumulating full thinking`() {
        val acc = accumulator()
        val delta = acc.onEventDeltas(
            """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"先检查"}}""",
        )
        assertEquals("先检查", delta.thinking)
        assertEquals("先检查", acc.build().fullThinking)
    }

    @Test
    fun `accumulates tool_use from block start and json deltas`() {
        val acc = accumulator()
        acc.onEvent(
            """{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_1","name":"run_shell","input":{}}}""",
        )
        acc.onEvent("""{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"command\":"}}""")
        acc.onEvent("""{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"\"ls\"}"}}""")
        acc.onEvent("""{"type":"message_delta","delta":{"stop_reason":"tool_use"}}""")
        val done = acc.build()
        assertEquals(1, done.toolCalls.size)
        assertEquals("run_shell", done.toolCalls[0].name)
        assertEquals("""{"command":"ls"}""", done.toolCalls[0].arguments)
        assertEquals("tool_use", done.finishReason)
    }

    @Test
    fun `ignores malformed events`() {
        val acc = accumulator()
        assertEquals(null, acc.onEvent("not json"))
        assertEquals(null, acc.onEvent("{}"))
        assertEquals("ok", acc.onEvent("""{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"ok"}}"""))
        assertEquals("ok", acc.build().fullText)
    }

    @Test
    fun `captures thinking signature into provider state for replay`() {
        val acc = accumulator()
        acc.onEvent("""{"type":"content_block_start","index":0,"content_block":{"type":"thinking"}}""")
        acc.onEventDeltas("""{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"想一下"}}""")
        acc.onEvent("""{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"sig-9"}}""")
        val state = acc.build().providerState
        assertTrue("必须带 signature：$state", state != null && state.contains("sig-9"))
        assertTrue("必须带 thinking 正文：$state", state!!.contains("想一下"))
    }

    // ---------- Wave2-A：上游终止标记（EOF 不能当成功） ----------

    @Test
    fun `sawTerminalEvent is false when stream stops mid answer`() {
        val acc = accumulator()
        acc.onEvent("""{"type":"message_start","message":{"usage":{"input_tokens":3}}}""")
        acc.onEvent("""{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"半截回答"}}""")
        assertFalse("没有 message_stop / stop_reason = 可能被切断", acc.sawTerminalEvent())
    }

    @Test
    fun `message_stop or stop_reason marks terminal`() {
        val byStop = accumulator()
        byStop.onEvent("""{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""")
        assertTrue(byStop.sawTerminalEvent())

        val byMessageStop = accumulator()
        byMessageStop.onEvent("""{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"ok"}}""")
        byMessageStop.onEvent("""{"type":"message_stop"}""")
        assertTrue(byMessageStop.sawTerminalEvent())
    }
}

class AnthropicUrlTest {
    @Test
    fun `normalizes host and versioned base URLs without duplicate v1`() {
        assertEquals("https://api.example.com/v1/messages", anthropicMessagesUrl("https://api.example.com"))
        assertEquals("https://api.example.com/v1/messages", anthropicMessagesUrl("https://api.example.com/v1"))
        assertEquals("https://api.example.com/v1/messages", anthropicMessagesUrl("https://api.example.com/v1/messages"))
    }
}
