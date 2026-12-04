package com.mobileagent.llm

/**
 * 模型价格表：把 token 换成钱，让用户看得见花费。
 *
 * 为什么自己维护一张小表（而不是引外部数据源）：
 * - LiteLLM 的 `model_prices_and_context_window.json` 是事实标准，但**整份很大**（几百 KB），
 *   打进 APK 或每次联网拉都不划算；本项目只需要十来个常用供应商的对话模型；
 * - 价格是**会变的**，所以这里的数字带"核对日期"，界面上要如实标注"以官方为准"；
 * - 查不到就返回 null —— 界面上显示「—」，**绝不瞎算**。
 *
 * 单位：**美元 / 百万 token**（各家官方报价的通用口径）。
 */
object ModelPricing {

    /** 单价（美元/百万 token）。cachedInput 为 null 表示该家没有缓存折扣价。 */
    data class Price(
        val input: Double,
        val output: Double,
        val cachedInput: Double? = null,
        /** 币种说明（暂时都是 USD，留字段以便将来支持人民币计价） */
        val currency: String = "USD",
    )

    /** 这张表的核对日期：界面上要显示，避免用户以为永远准。 */
    const val VERIFIED_AT = "2026-10"

    /**
     * 按模型名**前缀/包含**匹配（各家命名差异大，用包含最稳）。
     * 顺序有意义：更具体的写在前面（如 deepseek-chat 与 deepseek-reasoner 同价，但未来可能分化）。
     */
    private val TABLE: List<Triple<String, String, Price>> = listOf(
        // ---------- DeepSeek（本项目默认供应商）----------
        Triple("deepseek", "deepseek-chat", Price(input = 0.27, output = 1.10, cachedInput = 0.07)),
        Triple("deepseek", "deepseek-reasoner", Price(input = 0.55, output = 2.19, cachedInput = 0.14)),
        Triple("deepseek", "deepseek-v4", Price(input = 0.27, output = 1.10, cachedInput = 0.07)),
        Triple("deepseek", "deepseek-flash", Price(input = 0.27, output = 1.10, cachedInput = 0.07)),
        Triple("deepseek", "deepseek", Price(input = 0.27, output = 1.10, cachedInput = 0.07)),
        // ---------- OpenAI ----------
        Triple("openai", "gpt-4o-mini", Price(input = 0.15, output = 0.60, cachedInput = 0.075)),
        Triple("openai", "gpt-4o", Price(input = 2.50, output = 10.00, cachedInput = 1.25)),
        Triple("openai", "gpt-4.1-mini", Price(input = 0.40, output = 1.60, cachedInput = 0.10)),
        Triple("openai", "gpt-4.1", Price(input = 2.00, output = 8.00, cachedInput = 0.50)),
        Triple("openai", "o3-mini", Price(input = 1.10, output = 4.40, cachedInput = 0.55)),
        // ---------- Anthropic ----------
        Triple("anthropic", "claude-opus", Price(input = 15.00, output = 75.00, cachedInput = 1.50)),
        Triple("anthropic", "claude-sonnet", Price(input = 3.00, output = 15.00, cachedInput = 0.30)),
        Triple("anthropic", "claude-haiku", Price(input = 0.80, output = 4.00, cachedInput = 0.08)),
        Triple("anthropic", "claude-3-5", Price(input = 3.00, output = 15.00, cachedInput = 0.30)),
        // ---------- Google ----------
        Triple("google", "gemini-2.5-flash", Price(input = 0.30, output = 2.50)),
        Triple("google", "gemini-2.5-pro", Price(input = 1.25, output = 10.00)),
        Triple("google", "gemini-2.0-flash", Price(input = 0.10, output = 0.40)),
    )

    /**
     * 查单价。查不到返回 null（**调用方必须显示"—"，不许当 0**）。
     * @param modelId 模型 id（大小写不敏感，按包含匹配）
     */
    fun priceFor(modelId: String): Price? {
        val id = modelId.lowercase().trim()
        if (id.isEmpty()) return null
        // 先按 provider 分组里更长的 key 匹配，避免 deepseek-chat 抢了 deepseek-reasoner
        return TABLE
            .filter { id.contains(it.second) }
            .maxByOrNull { it.second.length }
            ?.third
    }

    /** 一次调用的花费（美元）。缓存命中的那部分按 cachedInput 计价。 */
    fun costOf(
        modelId: String,
        promptTokens: Int,
        completionTokens: Int,
        cachedTokens: Int = 0,
    ): Double? = costOf(
        modelId,
        promptTokens.toLong(),
        completionTokens.toLong(),
        cachedTokens.toLong(),
    )

    /**
     * 同上，但按 Long 累计（用量页是"全部时间"聚合值，几十亿 token 会溢出 Int）。
     * 内部全程用 Double 计算，不会因为中间量太大而失真。
     */
    fun costOf(
        modelId: String,
        promptTokens: Long,
        completionTokens: Long,
        cachedTokens: Long = 0L,
    ): Double? {
        val p = priceFor(modelId) ?: return null
        val prompt = promptTokens.coerceAtLeast(0L)
        val cached = cachedTokens.coerceIn(0L, prompt)
        val fresh = prompt - cached
        val cachedRate = p.cachedInput ?: p.input
        return (fresh / 1_000_000.0) * p.input +
            (cached / 1_000_000.0) * cachedRate +
            (completionTokens.coerceAtLeast(0L) / 1_000_000.0) * p.output
    }

    /** 给人看的金额：小于 1 分钱也要显示，别四舍五入成 $0.00。 */
    fun format(usd: Double): String = when {
        usd >= 1 -> String.format(java.util.Locale.US, "$%.2f", usd)
        usd >= 0.01 -> String.format(java.util.Locale.US, "$%.3f", usd)
        else -> String.format(java.util.Locale.US, "$%.4f", usd)
    }

    /**
     * 人民币估算（仅用于界面展示，**不参与任何计价逻辑**）。
     *
     * 为什么要有：用户对"$0.0047"没有体感，对"几分钱/几毛钱"有。汇率只是展示假设，
     * 界面上必须同时写清"按内置价目表估算、以服务商账单为准"。
     */
    fun formatCny(usd: Double, rate: Double = CNY_PER_USD): String {
        val cny = usd * rate
        return when {
            cny >= 100 -> "¥" + String.format(java.util.Locale.US, "%.0f", cny)
            cny >= 1 -> "¥" + String.format(java.util.Locale.US, "%.2f", cny)
            cny >= 0.01 -> "¥" + String.format(java.util.Locale.US, "%.3f", cny)
            else -> "¥" + String.format(java.util.Locale.US, "%.4f", cny)
        }
    }

    /**
     * 汇率（1 USD = ? CNY）。只是展示用的固定假设，随行情变会不准 ——
     * 所以界面必须写"以服务商账单为准"。2026-10 取 7.1。
     */
    const val CNY_PER_USD: Double = 7.1
}
