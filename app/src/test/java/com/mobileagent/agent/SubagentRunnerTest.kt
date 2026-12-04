package com.mobileagent.agent

import com.mobileagent.llm.LlmMessage
import com.mobileagent.llm.LlmToolCall
import com.mobileagent.llm.LlmToolDef
import com.mobileagent.llm.Role
import com.mobileagent.tools.ToolResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 子代理循环：独立消息链、只回摘要、步数上限强制收尾。
 * 这些都是"模型行为"的骨架约束，用假模型注入来锁住。
 */
class SubagentRunnerTest {

    private val anyTool = LlmToolDef("list_dir", "d", JsonObject(emptyMap()))

    @Test
    fun returnsFinalTextAsSummaryWhenNoToolCalls() {
        val runner = SubagentRunner(
            maxSteps = 5,
            callModel = { _, _ -> SubagentRunner.Reply("结论就一句话", emptyList()) },
            runTool = { error("不该执行任何工具") },
        )
        val outcome = runBlocking { runner.run("sys", "task", listOf(anyTool)) }
        assertEquals("结论就一句话", outcome.summary)
        assertEquals(1, outcome.steps)
        assertEquals(0, outcome.toolCalls)
        assertFalse(outcome.hitStepLimit)
    }

    @Test
    fun executesToolsAndFeedsResultsBackWithCorrectPairing() {
        var call = 0
        val secondRoundMessages = ArrayList<LlmMessage>()
        val executed = ArrayList<String>()
        val runner = SubagentRunner(
            maxSteps = 5,
            callModel = { messages, _ ->
                call++
                if (call == 1) {
                    SubagentRunner.Reply(
                        "先读一下",
                        listOf(LlmToolCall("c1", "read_file", "{\"path\":\"/a.txt\"}")),
                    )
                } else {
                    secondRoundMessages.addAll(messages)
                    SubagentRunner.Reply("结论：文件里是 hello", emptyList())
                }
            },
            runTool = { c ->
                executed.add(c.name)
                ToolResult.ok("1→hello")
            },
        )
        val outcome = runBlocking { runner.run("sys", "task", listOf(anyTool)) }
        assertEquals("结论：文件里是 hello", outcome.summary)
        assertEquals(2, outcome.steps)
        assertEquals(1, outcome.toolCalls)
        assertEquals(listOf("read_file"), executed)
        // 第二轮请求里必须有配对完整的 tool 回执（toolCallId 对齐，否则协议直接 400）
        val toolMsg = secondRoundMessages.last { it.role == Role.TOOL }
        assertEquals("c1", toolMsg.toolCallId)
        assertEquals("read_file", toolMsg.toolName)
        assertEquals("1→hello", toolMsg.content)
        // assistant 消息携带工具调用
        val assistant = secondRoundMessages.last { it.role == Role.ASSISTANT }
        assertEquals(1, assistant.toolCalls.size)
    }

    @Test
    fun hitsStepLimitThenGetsOneToolFreeWrapUpCall() {
        var modelCalls = 0
        var sawEmptyTools = false
        val runner = SubagentRunner(
            maxSteps = 2,
            callModel = { _, tools ->
                modelCalls++
                if (tools.isEmpty()) {
                    sawEmptyTools = true
                    SubagentRunner.Reply("收尾总结：查到 3 个文件", emptyList())
                } else {
                    SubagentRunner.Reply("继续查", listOf(LlmToolCall("c$modelCalls", "list_dir", "{}")))
                }
            },
            runTool = { ToolResult.ok("ok") },
        )
        val outcome = runBlocking { runner.run("sys", "task", listOf(anyTool)) }
        assertTrue(outcome.hitStepLimit)
        assertEquals(2, outcome.steps)
        assertEquals(2, outcome.toolCalls)
        assertEquals("收尾总结：查到 3 个文件", outcome.summary)
        assertTrue("收尾那一轮必须不带工具", sawEmptyTools)
        assertEquals("正常 2 轮 + 收尾 1 轮", 3, modelCalls)
    }

    @Test
    fun fallsBackToLastTextWhenWrapUpCallFails() {
        val runner = SubagentRunner(
            maxSteps = 1,
            callModel = { _, tools ->
                if (tools.isEmpty()) throw java.io.IOException("网络断了")
                SubagentRunner.Reply("发现了线索 A", listOf(LlmToolCall("c1", "list_dir", "{}")))
            },
            runTool = { ToolResult.ok("ok") },
        )
        val outcome = runBlocking { runner.run("sys", "task", listOf(anyTool)) }
        assertTrue(outcome.hitStepLimit)
        assertEquals("发现了线索 A", outcome.summary)
    }

    @Test
    fun appliesTruncationToToolResultsFedBack() {
        val captured = ArrayList<String>()
        val runner = SubagentRunner(
            maxSteps = 2,
            callModel = { messages, _ ->
                val toolMsg = messages.lastOrNull { it.role == Role.TOOL }
                if (toolMsg == null) {
                    SubagentRunner.Reply("查", listOf(LlmToolCall("c1", "read_file", "{}")))
                } else {
                    captured.add(toolMsg.content ?: "")
                    SubagentRunner.Reply("好了", emptyList())
                }
            },
            runTool = { ToolResult.ok("abcdef") },
            truncate = { "T:" + it.take(3) },
        )
        runBlocking { runner.run("sys", "task", listOf(anyTool)) }
        assertEquals(listOf("T:abc"), captured)
    }

    @Test
    fun renderCarriesMetaLineAndUsage() {
        val outcome = SubagentRunner.Outcome(
            summary = "正文结论",
            steps = 2,
            toolCalls = 3,
            hitStepLimit = true,
            usage = SubagentRunner.Usage(promptTokens = 1500, completionTokens = 300),
        )
        val text = outcome.render()
        assertTrue(text.contains("2 步 / 3 次工具调用"))
        assertTrue(text.contains("已达步数上限"))
        assertTrue(text.contains("输入 1.5k / 输出 300 tokens"))
        assertTrue(text.endsWith("正文结论"))
    }

    @Test
    fun emptySummaryIsRenderedHonestly() {
        val outcome = SubagentRunner.Outcome(
            summary = "",
            steps = 1,
            toolCalls = 0,
            hitStepLimit = false,
            usage = SubagentRunner.Usage(),
        )
        assertTrue(outcome.render().contains("（子代理没有给出文字结论）"))
    }

    @Test
    fun trimsOwnHistoryWhenContextBudgetIsExceeded() {
        // 子代理上下文预算：超了要丢掉最早的中间轮次，但 system/任务与最近一轮必须保留
        var calls = 0
        val seenSizes = ArrayList<Int>()
        var lastMessages: List<LlmMessage> = emptyList()
        val longOutput = "x".repeat(2_000)
        val runner = SubagentRunner(
            maxSteps = 6,
            maxContextTokens = 120,
            callModel = { messages, _ ->
                calls++
                seenSizes.add(messages.size)
                lastMessages = messages.toList()
                if (calls < 4) {
                    SubagentRunner.Reply(
                        "继续",
                        listOf(LlmToolCall("c$calls", "read_file", "{}")),
                    )
                } else {
                    SubagentRunner.Reply("done", emptyList())
                }
            },
            runTool = { ToolResult.ok(longOutput) },
            truncate = { it },
        )
        val outcome = runBlocking { runner.run("sys", "task", listOf(anyTool)) }
        assertEquals("done", outcome.summary)
        // 不裁剪的话第 3/4 轮会到 6/8 条；裁剪后稳定在 4 条（system+task+最近一轮）
        assertTrue("消息数应被裁剪: $seenSizes", seenSizes.last() <= 4)
        assertEquals("sys", lastMessages[0].content)
        assertEquals("task", lastMessages[1].content)
        // 协议配对不能被切坏：最后一条 assistant 的工具调用后面紧跟同 id 的 tool 结果
        val assistantIdx = lastMessages.indexOfLast { it.role == Role.ASSISTANT }
        assertTrue(assistantIdx >= 2)
        val toolAfter = lastMessages.drop(assistantIdx + 1).firstOrNull { it.role == Role.TOOL }
        assertTrue(toolAfter != null && toolAfter.toolCallId == lastMessages[assistantIdx].toolCalls.first().id)
    }

    @Test
    fun compactsEarlyStepsIntoSummaryWhenOverBudget() {
        // 超预算优先压缩（摘要保留），而不是直接丢；摘要内容必须能在后续请求里看到
        var compactions = 0
        val seen = ArrayList<List<LlmMessage>>()
        val long = "z".repeat(2_000)
        var calls = 0
        val runner = SubagentRunner(
            maxSteps = 8,
            maxContextTokens = 200,
            callModel = { messages, _ ->
                calls++
                seen.add(messages.toList())
                if (calls < 5) {
                    SubagentRunner.Reply("继续", listOf(LlmToolCall("c$calls", "read_file", "{}")))
                } else {
                    SubagentRunner.Reply("done", emptyList())
                }
            },
            runTool = { ToolResult.ok(long) },
            truncate = { it },
            compact = { _ ->
                compactions++
                "早期结论：已经确认 hello"
            },
        )
        val outcome = runBlocking { runner.run("sys", "task", listOf(anyTool)) }
        assertEquals("done", outcome.summary)
        assertTrue("超预算应触发压缩: $compactions", compactions > 0)
        val last = seen.last()
        assertEquals("sys", last[0].content)
        assertEquals("task", last[1].content)
        assertTrue(
            "压缩摘要要注入后续请求",
            last.any {
                it.role == Role.USER &&
                    it.content.orEmpty().contains(SubagentRunner.COMPACTED_MARKER) &&
                    it.content.orEmpty().contains("hello")
            },
        )
    }

    @Test
    fun fallsBackToDroppingWhenCompactionFails() {
        var compactions = 0
        val seen = ArrayList<List<LlmMessage>>()
        val long = "z".repeat(2_000)
        var calls = 0
        val runner = SubagentRunner(
            maxSteps = 8,
            maxContextTokens = 200,
            callModel = { messages, _ ->
                calls++
                seen.add(messages.toList())
                if (calls < 5) {
                    SubagentRunner.Reply("继续", listOf(LlmToolCall("c$calls", "read_file", "{}")))
                } else {
                    SubagentRunner.Reply("done", emptyList())
                }
            },
            runTool = { ToolResult.ok(long) },
            truncate = { it },
            compact = {
                compactions++
                null
            },
        )
        val outcome = runBlocking { runner.run("sys", "task", listOf(anyTool)) }
        assertEquals("done", outcome.summary)
        assertTrue("应尝试过压缩: $compactions", compactions > 0)
        // 压缩失败 → 兜底丢弃，不应出现压缩标记
        assertTrue(
            seen.flatten().none {
                it.content.orEmpty().contains(SubagentRunner.COMPACTED_MARKER)
            },
        )
    }

    // ---------- 2026-11-19：时间预算 + 超时强制收尾（真实用户"卡 10 分钟"投诉） ----------

    @Test
    fun progressTracksStepsToolCallsAndLastText() {
        var call = 0
        val runner = SubagentRunner(
            maxSteps = 5,
            callModel = { _, _ ->
                call++
                if (call == 1) SubagentRunner.Reply("第一步发现 A", listOf(LlmToolCall("c1", "list_dir", "{}")))
                else SubagentRunner.Reply("最终结论", emptyList())
            },
            runTool = { ToolResult.ok("ok") },
        )
        val progress = SubagentRunner.Progress()
        runBlocking { runner.run("sys", "task", listOf(anyTool), progress) }
        assertEquals(2, progress.steps)
        assertEquals(1, progress.toolCalls)
        assertEquals("最终结论", progress.lastAssistantText)
    }

    @Test
    fun forceWrapOutcomeRecoversPartialProgress() {
        val progress = SubagentRunner.Progress().apply {
            steps = 3; toolCalls = 5; lastAssistantText = "已确认登录接口在 /api/login，签名算法是 HMAC-SHA256"
        }
        val outcome = SubagentRunner.forceWrapOutcome(progress, 600L)
        assertTrue("必须是部分成果", outcome.partial)
        assertTrue(outcome.render().contains("强制收尾"))
        assertTrue("要写清已跑步数：${outcome.summary}", outcome.summary.contains("3 步"))
        assertTrue("要回收中断前的产出：${outcome.summary}", outcome.summary.contains("HMAC-SHA256"))
        assertEquals(3, outcome.steps)
        assertEquals(5, outcome.toolCalls)
    }

    @Test
    fun forceWrapOutcomeWithoutProgressIsHonest() {
        val outcome = SubagentRunner.forceWrapOutcome(null, 300L)
        assertTrue(outcome.partial)
        assertTrue("没有进度也要说人话：${outcome.summary}", outcome.summary.contains("尚未产出"))
    }

    @Test
    fun clampTimeoutSecBoundsAndDefaults() {
        assertEquals("缺省用工具默认", 600L, SubagentRunner.clampTimeoutSec(null, 600L))
        assertEquals("下限 60s", 60L, SubagentRunner.clampTimeoutSec(5.0, 600L))
        assertEquals("上限 1800s", 1800L, SubagentRunner.clampTimeoutSec(99999.0, 600L))
        assertEquals("范围内原样", 300L, SubagentRunner.clampTimeoutSec(300.0, 600L))
    }
}
