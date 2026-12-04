package com.mobileagent.llm

import com.mobileagent.llm.openai.OpenAiStreamAccumulator
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiStreamAccumulatorTest {

    private fun accumulator() = OpenAiStreamAccumulator(Json { ignoreUnknownKeys = true })

    @Test
    fun `accumulates text deltas and finish reason`() {
        val acc = accumulator()
        assertEquals("He", acc.onChunk("""{"choices":[{"index":0,"delta":{"content":"He"}}]}"""))
        assertEquals("llo", acc.onChunk("""{"choices":[{"index":0,"delta":{"content":"llo"}}]}"""))
        assertNull(acc.onChunk("""{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}"""))
        val completed = acc.build()
        assertEquals("Hello", completed.fullText)
        assertEquals("stop", completed.finishReason)
        assertTrue(completed.toolCalls.isEmpty())
    }

    @Test
    fun `accumulates streamed tool call fragments across chunks`() {
        val acc = accumulator()
        acc.onChunk(
            """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"tap","arguments":""}}]}}]}""",
        )
        acc.onChunk(
            """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\"element"}}]}}]}""",
        )
        acc.onChunk(
            """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"_id\":3}"}}]}}]}""",
        )
        val completed = acc.build()
        assertEquals(1, completed.toolCalls.size)
        val call = completed.toolCalls.first()
        assertEquals("call_1", call.id)
        assertEquals("tap", call.name)
        assertEquals("""{"element_id":3}""", call.arguments)
    }

    @Test
    fun `handles parallel tool calls by index`() {
        val acc = accumulator()
        acc.onChunk(
            """{"choices":[{"index":0,"delta":{"tool_calls":[""" +
                """{"index":1,"id":"b","function":{"name":"wait","arguments":"{}"}},""" +
                """{"index":0,"id":"a","function":{"name":"tap","arguments":"{}"}}]}}]}""",
        )
        val completed = acc.build()
        assertEquals(listOf("tap", "wait"), completed.toolCalls.map { it.name })
    }

    @Test
    fun `ignores malformed payloads and keeps parsing afterwards`() {
        val acc = accumulator()
        assertNull(acc.onChunk("not-json"))
        assertNull(acc.onChunk("[DONE]"))
        assertNull(acc.onChunk("{}"))
        assertNull(acc.onChunk(""))
        assertEquals("ok", acc.onChunk("""{"choices":[{"index":0,"delta":{"content":"ok"}}]}"""))
        assertEquals("ok", acc.build().fullText)
    }

    @Test
    fun `captures usage when present`() {
        val acc = accumulator()
        acc.onChunk("""{"choices":[],"usage":{"prompt_tokens":12,"completion_tokens":34}}""")
        val completed = acc.build()
        assertEquals(12, completed.promptTokens ?: -1)
        assertEquals(34, completed.completionTokens ?: -1)
    }

    @Test
    fun `tool call without name is dropped`() {
        val acc = accumulator()
        acc.onChunk("""{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{}"}}]}}]}""")
        assertTrue(acc.build().toolCalls.isEmpty())
    }

    @Test
    fun `null content delta does not break accumulation`() {
        val acc = accumulator()
        assertNull(acc.onChunk("""{"choices":[{"index":0,"delta":{"role":"assistant","content":null}}]}"""))
        assertEquals("hi", acc.onChunk("""{"choices":[{"index":0,"delta":{"content":"hi"}}]}"""))
        assertEquals("hi", acc.build().fullText)
    }

    // ---------- 2026-10 协议审计 P2-3：不带 index 的兼容端点（Ollama/自建中转） ----------

    @Test
    fun `without index different ids become separate calls`() {
        val acc = accumulator()
        acc.onChunk("""{"choices":[{"index":0,"delta":{"tool_calls":[{"id":"c1","function":{"name":"read_file","arguments":"{\"p\":\"a\"}"}}]}}]}""")
        acc.onChunk("""{"choices":[{"index":0,"delta":{"tool_calls":[{"id":"c2","function":{"name":"list_dir","arguments":"{\"p\":\"b\"}"}}]}}]}""")
        val completed = acc.build()
        assertEquals(2, completed.toolCalls.size)
        assertEquals("read_file", completed.toolCalls[0].name)
        assertEquals("""{"p":"a"}""", completed.toolCalls[0].arguments)
        assertEquals("list_dir", completed.toolCalls[1].name)
        assertEquals("""{"p":"b"}""", completed.toolCalls[1].arguments)
    }

    @Test
    fun `without index same id continues same call`() {
        val acc = accumulator()
        acc.onChunk("""{"choices":[{"index":0,"delta":{"tool_calls":[{"id":"c1","function":{"name":"run_shell","arguments":"{\"command\":\""}}]}}]}""")
        acc.onChunk("""{"choices":[{"index":0,"delta":{"tool_calls":[{"id":"c1","function":{"arguments":"ls\"}"}}]}}]}""")
        val completed = acc.build()
        assertEquals(1, completed.toolCalls.size)
        assertEquals("run_shell", completed.toolCalls[0].name)
        assertEquals("""{"command":"ls"}""", completed.toolCalls[0].arguments)
    }

    // ---------- Wave2-A：上游终止标记（EOF 不能当成功） ----------

    @Test
    fun `sawTerminalEvent is false until finish_reason arrives`() {
        val acc = accumulator()
        acc.onChunk("""{"choices":[{"index":0,"delta":{"content":"半截回答"}}]}""")
        assertFalse("只有内容没有 finish_reason = 可能被切断", acc.sawTerminalEvent())
        acc.onChunk("""{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""")
        assertTrue(acc.sawTerminalEvent())
    }

    @Test
    fun `sawTerminalEvent also covers tool_call finish`() {
        val acc = accumulator()
        acc.onChunk(
            """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"c1","function":{"name":"tap","arguments":"{}"}}]}}]}""",
        )
        assertFalse(acc.sawTerminalEvent())
        acc.onChunk("""{"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""")
        assertTrue(acc.sawTerminalEvent())
    }
}
