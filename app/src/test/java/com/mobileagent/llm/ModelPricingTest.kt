package com.mobileagent.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 成本计算。口径必须明确，否则算出来的钱是错的：
 * - 单位是"美元 / 百万 token"；
 * - **缓存命中的输入按缓存价**（比普通输入便宜得多，不分档算就会高估）；
 * - 查不到价格就返回 null，界面显示「—」，**不许当 0**。
 */
class ModelPricingTest {

    @Test
    fun findsCommonModelsBySubstring() {
        assertNotNull(ModelPricing.priceFor("deepseek-chat"))
        assertNotNull(ModelPricing.priceFor("deepseek-v4-pro"))
        assertNotNull(ModelPricing.priceFor("claude-sonnet-4"))
        assertNotNull(ModelPricing.priceFor("gpt-4o-mini"))
        assertNotNull(ModelPricing.priceFor("gemini-2.5-flash"))
        assertNull("不认识的模型不许瞎给价", ModelPricing.priceFor("some-unknown-model"))
        assertNull(ModelPricing.priceFor(""))
    }

    @Test
    fun longerNameWinsToAvoidWrongMatch() {
        // deepseek-chat 与 deepseek-reasoner 都在表里，不能被更短的前缀抢走
        val chat = ModelPricing.priceFor("deepseek-chat")!!
        val reasoner = ModelPricing.priceFor("deepseek-reasoner")!!
        assertTrue("reasoner 应该比 chat 贵", reasoner.output > chat.output)
    }

    @Test
    fun cachedInputIsCheaperThanFreshInput() {
        val fresh = ModelPricing.costOf("deepseek-chat", promptTokens = 1_000_000, completionTokens = 0)!!
        val cached = ModelPricing.costOf(
            "deepseek-chat", promptTokens = 1_000_000, completionTokens = 0, cachedTokens = 1_000_000,
        )!!
        assertTrue("缓存命中必须更便宜：fresh=$fresh cached=$cached", cached < fresh)
    }

    @Test
    fun costScalesWithTokens() {
        val oneMillion = ModelPricing.costOf("deepseek-chat", 1_000_000, 0)!!
        val halfMillion = ModelPricing.costOf("deepseek-chat", 500_000, 0)!!
        assertEquals(oneMillion / 2, halfMillion, 0.0001)
    }

    @Test
    fun separatesInputAndOutputPricing() {
        // 输出通常比输入贵，两者不能混算
        val p = ModelPricing.priceFor("deepseek-chat")!!
        assertTrue("输出单价应高于输入", p.output > p.input)
        val onlyInput = ModelPricing.costOf("deepseek-chat", 1_000_000, 0)!!
        val onlyOutput = ModelPricing.costOf("deepseek-chat", 0, 1_000_000)!!
        assertTrue(onlyOutput > onlyInput)
    }

    @Test
    fun unknownModelYieldsNullNotZero() {
        // 这是关键：算不出来必须返回 null（界面显示"—"），返回 0 会让用户以为不要钱
        assertNull(ModelPricing.costOf("mystery-model", 1_000_000, 1_000_000))
    }

    @Test
    fun cachedTokensAreClampedToPromptTokens() {
        // 脏数据（缓存数 > 输入数）不能算出负数
        val c = ModelPricing.costOf("deepseek-chat", promptTokens = 100, completionTokens = 0, cachedTokens = 9999)!!
        assertTrue("不能为负：$c", c >= 0)
    }

    @Test
    fun tinyAmountsAreStillVisible() {
        // 小于 1 分钱也要显示出来，不能四舍五入成 $0.00
        val s = ModelPricing.format(0.0003)
        assertTrue("小额要显示有效数字：$s", s.contains("0.0003"))
        assertEquals("$1.50", ModelPricing.format(1.5))
    }

    /**
     * 2026-10-29：界面开始同时显示人民币估算（用户对 $0.0047 没体感，对"几分钱"有）。
     * 注意：人民币只是**展示换算**，计价逻辑仍全用美元。
     */
    @Test
    fun cnyFormattingKeepsPrecisionForTinyAmounts() {
        // 0.0040 USD * 7.1 ≈ ¥0.0284 → 三分钱这个量级要看得见
        assertTrue(ModelPricing.formatCny(0.0040).startsWith("¥0.028"))
        // 1 USD → ¥7.10（两位小数）
        assertEquals("¥7.10", ModelPricing.formatCny(1.0))
        // 大额不显示多余小数
        assertEquals("¥710", ModelPricing.formatCny(100.0))
    }

    @Test
    fun cnyRateIsExplicitAndOverridable() {
        // 汇率是展示假设，必须可以显式传入（测试/将来调价时不用改常量）
        assertEquals("¥7.00", ModelPricing.formatCny(1.0, rate = 7.0))
        assertEquals(7.1, ModelPricing.CNY_PER_USD, 0.0001)
    }

    @Test
    fun longOverloadHandlesHugeTotalsWithoutOverflow() {
        // 用量页"全部时间"可能几十亿 token，Int 重载会溢出 —— Long 重载必须算对
        val cost = ModelPricing.costOf(
            "deepseek-flash",
            promptTokens = 5_000_000_000L,
            completionTokens = 0L,
            cachedTokens = 0L,
        )
        assertTrue("必须算得出来", cost != null)
        // 5e9 / 1e6 * 0.27 = $1350
        assertTrue("金额要按 Double 算：$cost", cost!! > 1000.0 && cost < 2000.0)
        assertNull(ModelPricing.costOf("mystery-model", 1L, 1L, 0L))
    }
}
