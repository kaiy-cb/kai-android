package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 上下文窗口自动识别（2026-11-20 用户拍板）：
 * 用户自配渠道（中转站/自建端点）的模型接口通常不返回窗口 → 只能按兜底值跑；
 * 上游报"超出上下文"时往往带真实上限，读出来写进设置，之后就不用再猜。
 *
 * 这里锁死两件事：① 各家报错措辞能读出正确数字；② 用户手动设的窗口不被偷偷覆盖。
 */
class ContextLimitLearningTest {

    @Test
    fun `parses openai style maximum context length`() {
        assertEquals(
            131_072,
            parseContextLimitFromError(
                "HTTP 400: {\"error\":{\"message\":\"This model's maximum context length is 131072 tokens. " +
                    "However, your messages resulted in 140000 tokens.\"}}",
            ),
        )
    }

    @Test
    fun `parses anthropic style limit`() {
        assertEquals(
            200_000,
            parseContextLimitFromError(
                "prompt is too long: 213456 tokens > 200000 maximum",
            ),
        )
    }

    @Test
    fun `parses context window phrasing`() {
        assertEquals(65_536, parseContextLimitFromError("exceeds the context window of 65536 tokens"))
        assertEquals(32_768, parseContextLimitFromError("context window 32768 exceeded"))
    }

    @Test
    fun `parses chinese upstream wording`() {
        assertEquals(65_536, parseContextLimitFromError("上下文长度超过上限 65536，请缩短输入"))
        assertEquals(131_072, parseContextLimitFromError("上下文窗口最大 131072 tokens"))
    }

    @Test
    fun `ignores unrelated numbers`() {
        // max_tokens（输出上限）不能当成上下文窗口
        assertNull(parseContextLimitFromError("HTTP 400: max_tokens must be <= 8192"))
        // 请求 id / 字符数 / 时间戳之类
        assertNull(parseContextLimitFromError("request id 202611201234567890 failed"))
        assertNull(parseContextLimitFromError("字符串长度 10000 超过限制"))
        assertNull(parseContextLimitFromError(""))
        assertNull(parseContextLimitFromError(null))
    }

    @Test
    fun `ignores implausible window sizes`() {
        // 小于 4096（不像真实窗口）→ 不采信
        assertNull(parseContextLimitFromError("maximum context length is 1024 tokens"))
        // 大于 4M → 不采信（怕是别的数字）
        assertNull(parseContextLimitFromError("maximum context length is 99999999 tokens"))
    }

    @Test
    fun `applies learned limit when current value is a fallback`() {
        val d = decideContextLimitLearning(parsed = 131_072, currentWindow = 262_144, manualSource = false)
        assertEquals(ContextLimitLearning.Applied(131_072), d)
    }

    @Test
    fun `never overrides a manually configured window`() {
        val d = decideContextLimitLearning(parsed = 131_072, currentWindow = 200_000, manualSource = true)
        assertEquals(ContextLimitLearning.SuggestOnly(131_072, 200_000), d)
    }

    @Test
    fun `does nothing when parsed value matches or exceeds current window`() {
        assertEquals(
            ContextLimitLearning.None,
            decideContextLimitLearning(parsed = 131_072, currentWindow = 131_072, manualSource = false),
        )
        // 报超限却"读到更大值"说明数字可能是别的字段，不采信、不往上调
        assertEquals(
            ContextLimitLearning.None,
            decideContextLimitLearning(parsed = 262_144, currentWindow = 131_072, manualSource = false),
        )
        assertEquals(
            ContextLimitLearning.None,
            decideContextLimitLearning(parsed = null, currentWindow = 131_072, manualSource = false),
        )
    }

    @Test
    fun `manual sources are recognized`() {
        assertTrue(isManualWindowSource("模型自定义"))
        assertTrue(isManualWindowSource("该供应商设置"))
        assertTrue(isManualWindowSource("手动设置"))
        assertFalse(isManualWindowSource("接口返回"))
        assertFalse(isManualWindowSource("供应商默认"))
        assertFalse(isManualWindowSource("自动识别"))
        assertFalse(isManualWindowSource(null))
    }
}
