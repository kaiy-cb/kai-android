package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 流式合批纯函数单测（2026-11-10 性能优化）。
 *
 * 目标：证明 48ms 合批不会改变最终展示内容——文本/思考按 step 追加、工具输出按 callId
 * 合并并截断、工具结束后迟到的输出被丢弃（避免历史卡片被污染）。
 */
class StreamDeltaBatchTest {

    private fun tool(
        callId: String = "c1",
        status: ToolStatus = ToolStatus.RUNNING,
        output: String? = null,
    ) = ToolCard(callId, "run_shell", "{}", status, output, null)

    @Test
    fun `text deltas append to same step and start a new step`() {
        val start = listOf(LiveStep(1, "", "", emptyList()))
        val out = applyStreamDeltas(
            start,
            listOf(
                StreamDelta.Text(1, "Hello"),
                StreamDelta.Text(1, " world"),
                StreamDelta.Text(2, "Next"),
            ),
        )

        assertEquals(2, out.size)
        assertEquals("Hello world", out[0].text)
        assertEquals("Next", out[1].text)
    }

    @Test
    fun `thinking deltas stay separate from text on the same step`() {
        val out = applyStreamDeltas(
            emptyList(),
            listOf(
                StreamDelta.Thinking(1, "plan"),
                StreamDelta.Text(1, "answer"),
            ),
        )

        assertEquals(1, out.size)
        assertEquals("plan", out[0].thinking)
        assertEquals("answer", out[0].text)
    }

    @Test
    fun `tool output appends to running card and keeps last 8000 chars`() {
        val longChunk = "x".repeat(7900)
        val out = applyStreamDeltas(
            listOf(LiveStep(1, "", "", listOf(tool()))),
            listOf(
                StreamDelta.ToolOutput(callId = "c1", chunk = longChunk),
                StreamDelta.ToolOutput(callId = "c1", chunk = "y".repeat(200)),
            ),
        )

        val output = out[0].tools[0].output.orEmpty()
        assertEquals(8000, output.length)
        assertTrue(output.endsWith("y".repeat(200)))
    }

    @Test
    fun `late output for finished tool is dropped`() {
        val out = applyStreamDeltas(
            listOf(LiveStep(1, "", "", listOf(tool(status = ToolStatus.OK, output = "done")))),
            listOf(StreamDelta.ToolOutput(callId = "c1", chunk = "late")),
        )

        assertEquals("done", out[0].tools[0].output)
    }
}
