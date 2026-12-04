package com.mobileagent.agent

import com.mobileagent.util.headTailClip
import com.mobileagent.util.oversizeNote
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave2-A 纯函数契约：协议健壮性（工具参数校验/长度截断识别）、工具输出预算、
 * 失败/未验收的结构化收尾、首尾截断。
 *
 * 这些逻辑都在 AgentLoop.companion 里，不依赖 Android 运行时，可直接单测。
 */
class Wave2ToolResultBudgetTest {

    // ---------- 工具参数校验（非法/被截断的参数绝不能执行） ----------

    @Test
    fun `valid tool arguments must be a json object`() {
        assertTrue(AgentLoop.isValidToolArguments("{}"))
        assertTrue(AgentLoop.isValidToolArguments("""{"path":"/sdcard/a"}"""))
        assertTrue("空参数按 {} 处理", AgentLoop.isValidToolArguments("   "))
        // 半截 JSON（被输出长度砍断的典型形态）绝不能执行
        assertFalse("被截断的参数不能执行", AgentLoop.isValidToolArguments("{\"path\":"))
        assertFalse("数组不是工具参数", AgentLoop.isValidToolArguments("""[1,2]"""))
        assertFalse(AgentLoop.isValidToolArguments("not-json"))
    }

    // ---------- finish_reason 归一化（各协议大小写/命名不同） ----------

    @Test
    fun `truncated finish reasons cover provider variants`() {
        assertTrue(AgentLoop.isTruncatedFinishReason("length"))
        assertTrue(AgentLoop.isTruncatedFinishReason("max_tokens"))
        assertTrue(AgentLoop.isTruncatedFinishReason("MAX_TOKENS"))
        assertTrue(AgentLoop.isTruncatedFinishReason("max_output_tokens"))
        assertTrue(AgentLoop.isTruncatedFinishReason("max_completion_tokens"))
        assertFalse(AgentLoop.isTruncatedFinishReason("stop"))
        assertFalse(AgentLoop.isTruncatedFinishReason("tool_calls"))
        assertFalse(AgentLoop.isTruncatedFinishReason(null))
    }

    // ---------- 单步工具结果聚合预算 ----------

    @Test
    fun `step output slice shrinks with usage`() {
        assertEquals(AgentLoop.TOOL_OUTPUT_MAX_CHARS, AgentLoop.toolOutputSlice(0))
        assertEquals(4_000, AgentLoop.toolOutputSlice(20_000))
        assertEquals(0, AgentLoop.toolOutputSlice(AgentLoop.STEP_TOOL_OUTPUT_BUDGET_CHARS))
        assertEquals("预算用尽后不再给正文字符，走落盘", 0, AgentLoop.toolOutputSlice(100_000))
    }

    // ---------- 结构化收尾（失败/未验收） ----------

    @Test
    fun `structured summary has progress done blocker and next step`() {
        val text = AgentLoop.buildStructuredSummary(
            title = "本轮未完成",
            lastText = "已把页面框架写好了，但表单还没做",
            steps = 7,
            problem = "HTTP 400: max_tokens exceeded",
            nextStep = "点「继续」重试",
        )
        assertTrue(text.contains("## 本轮未完成"))
        assertTrue(text.contains("已执行 7 步"))
        assertTrue(text.contains("已完成"))
        assertTrue(text.contains("页面框架"))
        assertTrue(text.contains("卡点"))
        assertTrue(text.contains("HTTP 400"))
        assertTrue(text.contains("下一步"))
        assertTrue(text.contains("继续"))
    }

    @Test
    fun `structured summary tolerates missing partial text`() {
        val text = AgentLoop.buildStructuredSummary(
            title = "本轮未完成",
            lastText = null,
            steps = 0,
            problem = "网络中断",
            nextStep = "检查网络后重试",
        )
        assertTrue(text.contains("暂无可用的阶段性结论"))
        assertTrue(text.contains("网络中断"))
    }

    @Test
    fun `recovery hints are actionable chinese`() {
        assertTrue(AgentLoop.recoveryHint("HTTP 401: invalid api key").contains("API Key"))
        assertTrue(AgentLoop.recoveryHint("HTTP 429: rate limit").contains("限流"))
        assertTrue(AgentLoop.recoveryHint("HTTP 400: context_length_exceeded").contains("压缩"))
        assertTrue(AgentLoop.recoveryHint("request timeout").contains("网络"))
        assertTrue(AgentLoop.recoveryHint("something weird").contains("继续"))
        // 工具调用配对 400 不能误报成"余额/额度"或泛泛的 400 文案
        val pairing = AgentLoop.recoveryHint(
            "HTTP 400: An assistant message with 'tool_calls' must be followed by tool messages " +
                "responding to each 'tool_call_id'.",
        )
        assertTrue(pairing.contains("配对"))
        assertTrue(!pairing.contains("余额"))
    }

    // ---------- 首尾截断 / 全文落盘说明 ----------

    @Test
    fun `head tail clip keeps both ends`() {
        val body = "HEAD" + "x".repeat(1_000) + "TAIL"
        val clipped = headTailClip(body, headChars = 100, tailChars = 100)
        assertTrue(clipped.startsWith("HEAD"))
        assertTrue(clipped.endsWith("TAIL"))
        assertTrue(clipped.length < 400)
        // 短文本原样返回
        assertEquals("short", headTailClip("short", 100, 100))
        // headChars 至少保留 1 个字符，不会返回空串
        assertTrue(headTailClip(body, headChars = 0, tailChars = 0).isNotEmpty())
    }

    @Test
    fun `oversize note points at spilled file`() {
        val note = oversizeNote("/sdcard/KAI/sessions/1/tool-outputs/run_shell-c1.txt", 88_000)
        assertTrue(note.contains("88000"))
        assertTrue(note.contains("run_shell-c1.txt"))
        assertTrue(note.contains("read_file"))
    }
}
