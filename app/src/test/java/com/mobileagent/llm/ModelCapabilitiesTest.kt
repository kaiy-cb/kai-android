package com.mobileagent.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCapabilitiesTest {

    @Test
    fun `openai reasoning models expose low medium high max`() {
        val efforts = ModelCapabilities.effortsFor("gpt-5.2")
        assertEquals(
            listOf(
                ReasoningEffort.DEFAULT,
                ReasoningEffort.LOW,
                ReasoningEffort.MEDIUM,
                ReasoningEffort.HIGH,
                ReasoningEffort.MAX,
            ),
            efforts,
        )
        // GPT 系官方支持到 max，原样发送（用户实测确认）
        assertEquals("max", ModelCapabilities.wireEffortFor("gpt-5.2", ReasoningEffort.MAX))
        assertTrue(ModelCapabilities.hasEffortOptions("gpt-5.2"))
        assertTrue(ModelCapabilities.hasEffortOptions("gpt-6.1-sol"))
        assertTrue(ModelCapabilities.hasEffortOptions("o3-mini"))
    }

    @Test
    fun `plain openai models have no effort options`() {
        assertEquals(listOf(ReasoningEffort.DEFAULT), ModelCapabilities.effortsFor("gpt-4o"))
        assertEquals(listOf(ReasoningEffort.DEFAULT), ModelCapabilities.effortsFor("gpt-4.1"))
        assertFalse(ModelCapabilities.hasEffortOptions("gpt-4o"))
    }

    @Test
    fun `grok only supports low and high`() {
        assertEquals(
            listOf(ReasoningEffort.DEFAULT, ReasoningEffort.LOW, ReasoningEffort.HIGH),
            ModelCapabilities.effortsFor("grok-4"),
        )
        assertEquals("high", ModelCapabilities.wireEffortFor("grok-4", ReasoningEffort.HIGH))
        assertEquals("high", ModelCapabilities.wireEffortFor("grok-4", ReasoningEffort.MAX))
        assertEquals("low", ModelCapabilities.wireEffortFor("grok-3-mini", ReasoningEffort.LOW))
    }

    @Test
    fun `claude uses thinking budget instead of reasoning effort`() {
        val efforts = ModelCapabilities.effortsFor("claude-sonnet-4-5")
        assertTrue(efforts.contains(ReasoningEffort.MAX))
        // Claude 不发送 reasoning_effort，而是 thinking budget
        assertEquals(null, ModelCapabilities.wireEffortFor("claude-sonnet-4-5", ReasoningEffort.HIGH))
        assertEquals(8192, ModelCapabilities.thinkingBudgetFor("claude-sonnet-4-5", ReasoningEffort.MEDIUM))
        assertEquals(32768, ModelCapabilities.thinkingBudgetFor("claude-opus-4-1", ReasoningEffort.MAX))
        assertEquals(null, ModelCapabilities.thinkingBudgetFor("claude-sonnet-4-5", ReasoningEffort.DEFAULT))
    }

    @Test
    fun `old claude has no thinking`() {
        assertEquals(listOf(ReasoningEffort.DEFAULT), ModelCapabilities.effortsFor("claude-3-5-sonnet"))
    }

    @Test
    fun `gemini 2_5 and later support thinking budget`() {
        assertTrue(ModelCapabilities.hasEffortOptions("gemini-2.5-pro"))
        assertTrue(ModelCapabilities.hasEffortOptions("gemini-2.5-flash"))
        assertEquals(16384, ModelCapabilities.thinkingBudgetFor("gemini-2.5-pro", ReasoningEffort.HIGH))
        assertFalse(ModelCapabilities.hasEffortOptions("gemini-1.5-pro"))
    }

    @Test
    fun `gemini 3 and later switch to thinkingLevel instead of budget`() {
        // 调研结论：Gemini 3.5 起旧 thinkingBudget 参数会直接报错，必须用 thinkingLevel
        assertTrue(ModelCapabilities.geminiUsesThinkingLevel("gemini-3-pro"))
        assertTrue(ModelCapabilities.geminiUsesThinkingLevel("gemini-3.5-flash"))
        assertTrue(ModelCapabilities.geminiUsesThinkingLevel("google/gemini-3-pro"))
        assertFalse(ModelCapabilities.geminiUsesThinkingLevel("gemini-2.5-pro"))
        assertFalse(ModelCapabilities.geminiUsesThinkingLevel("deepseek-v4-pro"))
        // 3.x 不应再返回预算数值（否则请求会报错）
        assertEquals(null, ModelCapabilities.thinkingBudgetFor("gemini-3-pro", ReasoningEffort.HIGH))
        assertEquals("HIGH", ModelCapabilities.geminiThinkingLevel(ReasoningEffort.HIGH))
        assertEquals("LOW", ModelCapabilities.geminiThinkingLevel(ReasoningEffort.LOW))
        assertEquals("HIGH", ModelCapabilities.geminiThinkingLevel(ReasoningEffort.MAX))
        assertEquals(null, ModelCapabilities.geminiThinkingLevel(ReasoningEffort.DEFAULT))
        // 3.x 依然展示档位入口
        assertTrue(ModelCapabilities.hasEffortOptions("gemini-3-pro"))
    }

    @Test
    fun `declared levels from official models api take priority`() {
        // DeepSeek /models 实际返回：effort.supported_levels = ["low","high","max"]
        val declared = listOf("low", "high", "max")
        val efforts = ModelCapabilities.effortsFor("deepseek-flash", declared)
        assertEquals(
            listOf(ReasoningEffort.DEFAULT, ReasoningEffort.LOW, ReasoningEffort.HIGH, ReasoningEffort.MAX),
            efforts,
        )
        assertEquals(ModelCapabilities.EffortSource.DECLARED, ModelCapabilities.effortSource("deepseek-flash", declared))
        assertTrue(ModelCapabilities.hasEffortOptions("deepseek-flash", declared))
        assertTrue(ModelCapabilities.isEffortSupported("deepseek-flash", ReasoningEffort.MAX, declared))
        // 声明里没有 medium，就不应出现
        assertFalse(ModelCapabilities.isEffortSupported("deepseek-flash", ReasoningEffort.MEDIUM, declared))
    }

    @Test
    fun `unknown models still offer generic levels instead of hiding`() {
        // 用户要求：模型未声明时也展示强度入口（选择后随请求发送）
        val efforts = ModelCapabilities.effortsFor("some-unknown-model")
        assertEquals(
            listOf(ReasoningEffort.DEFAULT, ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH),
            efforts,
        )
        assertEquals(ModelCapabilities.EffortSource.ASSUMED, ModelCapabilities.effortSource("some-unknown-model"))
        assertTrue(ModelCapabilities.hasEffortOptions("some-unknown-model"))
        // 未确认的模型按选择原样发送
        assertEquals("high", ModelCapabilities.wireEffortFor("some-unknown-model", ReasoningEffort.HIGH))
        assertEquals("low", ModelCapabilities.wireEffortFor("deepseek-v4-pro", ReasoningEffort.LOW))
    }

    @Test
    fun `deepseek without declaration falls back to family levels`() {
        // DeepSeek 官方取值域为 low / high / max（无 medium）；未同步模型列表时按族推断
        val efforts = ModelCapabilities.effortsFor("deepseek-v4-pro")
        assertEquals(
            listOf(ReasoningEffort.DEFAULT, ReasoningEffort.LOW, ReasoningEffort.HIGH, ReasoningEffort.MAX),
            efforts,
        )
        assertEquals(ModelCapabilities.EffortSource.FAMILY, ModelCapabilities.effortSource("deepseek-v4-pro"))
        assertTrue(ModelCapabilities.hasEffortOptions("deepseek-v4-pro"))
        assertFalse(ModelCapabilities.isEffortSupported("deepseek-v4-pro", ReasoningEffort.MEDIUM))
    }

    @Test
    fun `declared level aliases are normalized`() {
        // GPT-5 系官方 minimal 档 → 映射为 low；codex-max 的 xhigh → 映射为 max；none 不产生档位
        val efforts = ModelCapabilities.effortsFor("any-model", listOf("none", "minimal", "low", "xhigh"))
        assertEquals(
            listOf(ReasoningEffort.DEFAULT, ReasoningEffort.LOW, ReasoningEffort.MAX),
            efforts,
        )
    }

    @Test
    fun `provider prefixed ids are handled`() {
        assertTrue(ModelCapabilities.hasEffortOptions("openai/gpt-5.2"))
        assertTrue(ModelCapabilities.hasEffortOptions("anthropic/claude-sonnet-4.5"))
        assertTrue(ModelCapabilities.hasEffortOptions("google/gemini-2.5-flash"))
        assertEquals("high", ModelCapabilities.wireEffortFor("openai/gpt-5.2", ReasoningEffort.HIGH))
    }

    @Test
    fun `effort support check works for reset logic`() {
        assertTrue(ModelCapabilities.isEffortSupported("gpt-5.2", ReasoningEffort.HIGH))
        assertTrue(ModelCapabilities.isEffortSupported("gpt-5.2", ReasoningEffort.MAX))
        assertTrue(ModelCapabilities.isEffortSupported("deepseek-v4-pro", ReasoningEffort.HIGH))
        assertTrue(ModelCapabilities.isEffortSupported("claude-sonnet-4-5", ReasoningEffort.MAX))
        // 缺省声明时，声明的档位优先
        assertTrue(ModelCapabilities.isEffortSupported("deepseek-flash", ReasoningEffort.MAX, listOf("low", "high", "max")))
        assertFalse(ModelCapabilities.isEffortSupported("deepseek-flash", ReasoningEffort.MEDIUM, listOf("low", "high", "max")))
    }

    @Test
    fun `default never sends a wire value`() {
        assertEquals(null, ModelCapabilities.wireEffortFor("gpt-5.2", ReasoningEffort.DEFAULT))
        assertEquals(null, ModelCapabilities.wireEffortFor("grok-4", ReasoningEffort.DEFAULT))
        // Claude/Gemini 走 thinking 预算而不发 reasoning_effort
        assertEquals(null, ModelCapabilities.wireEffortFor("claude-sonnet-4-5", ReasoningEffort.HIGH))
        assertEquals(null, ModelCapabilities.wireEffortFor("gemini-2.5-pro", ReasoningEffort.HIGH))
    }
}
