package com.mobileagent.agent.compaction

/**
 * 工具结果剪枝（移植自 DeepSeek Harness `compaction/compaction-tool-result-pruner` 的设计，MIT；
 * 见 `THIRD_PARTY_NOTICES.md` 与 `docs/DESIGN-COMPACTION-ENHANCEMENTS.md`）。
 *
 * 背景：一次长任务里工具输出（日志、搜索结果、cat 大文件）经常是上下文大头；DSH 的做法是
 * **确定性的"头 + 尾"保留、中间替换为标记**，按 Unicode **码点**计数（不按 UTF-16 code unit，
 * 避免把代理对切坏），并把每次替换记账，便于回放与成本核算。
 *
 * 本文件是纯逻辑（无 Android/DB 依赖），由上下文装配/压缩流程调用：
 * - [pruneText]：超预算文本 → 剪枝后文本（保留头/尾 + 标记）；不超预算 → null；
 * - [pruneAll]：批量剪枝 + 汇总（被替换条数、减少的码点数）。
 *
 * KAI v1 不做持久化替换（那是 DSH 的 session surface 概念）；先用于"送模型前的上下文瘦身"。
 */
object ToolResultPruner {

    /** 默认单条工具结果预算（码点数）。注意：这是"送模型前"的瘦身，不改变落库内容。 */
    const val DEFAULT_BUDGET_CHARS = 8_000

    /** 保留头部/尾部比例（合计 < 1，余量给标记）。 */
    private const val HEAD_RATIO = 0.45
    private const val TAIL_RATIO = 0.45

    /** 预算过小时（小于此值）退化为"截断 + 标记"，不再做头尾拆分。 */
    private const val MIN_SPLIT_BUDGET = 64

    /** 按 Unicode 码点计数（与 DSH 一致；非 UTF-16 code unit）。 */
    fun measureChars(text: String): Int = text.codePointCount(0, text.length)

    /**
     * 剪枝一条超预算文本：保留头 [HEAD_RATIO]、尾 [TAIL_RATIO]，中间替换成标记。
     * @return 剪枝后的文本；文本未超预算时返回 null（调用方保持原样）。
     */
    fun pruneText(text: String, budgetChars: Int = DEFAULT_BUDGET_CHARS): String? {
        val budget = budgetChars.coerceAtLeast(0)
        val total = measureChars(text)
        if (total <= budget) return null
        if (budget == 0) return PRUNED_EMPTY
        if (budget < MIN_SPLIT_BUDGET) {
            // 预算太小：只留头 + 单字符省略号，保证结果正好不超过预算
            val head = substringByCodePoints(text, 0, (budget - 1).coerceAtLeast(0))
            return head + ELLIPSIS
        }
        val headChars = (budget * HEAD_RATIO).toInt().coerceAtLeast(0)
        val tailChars = (budget * TAIL_RATIO).toInt().coerceAtLeast(0)
        val removed = (total - headChars - tailChars).coerceAtLeast(0)
        val head = substringByCodePoints(text, 0, headChars)
        val tail = substringByCodePoints(text, total - tailChars, total)
        return head + "\n" + marker(removed) + "\n" + tail
    }

    /** 剪枝后文本的标记（含被裁剪码点数，便于识别与统计）。 */
    fun marker(removedChars: Int): String = "…[tool result pruned, $removedChars chars]…"

    /**
     * 批量剪枝：逐条处理，返回被替换的条目与总减少码点数。
     * 不超预算的条目不出现在结果里（调用方按 index 对照原列表）。
     */
    fun pruneAll(texts: List<String>, budgetChars: Int = DEFAULT_BUDGET_CHARS): PruneResult {
        val pruned = ArrayList<PrunedEntry>()
        var removed = 0
        texts.forEachIndexed { index, text ->
            val out = pruneText(text, budgetChars) ?: return@forEachIndexed
            val before = measureChars(text)
            val after = measureChars(out)
            removed += (before - after).coerceAtLeast(0)
            pruned += PrunedEntry(index = index, charsBefore = before, charsAfter = after)
        }
        return PruneResult(pruned = pruned, charsRemoved = removed)
    }

    /** 一次落地替换的记账（对应 DSH `PrunedEntry`）。 */
    data class PrunedEntry(
        /** 在该批次列表中的下标。 */
        val index: Int,
        val charsBefore: Int,
        val charsAfter: Int,
    )

    /** 一次批量剪枝的汇总（对应 DSH `PruneResult`）。 */
    data class PruneResult(
        val pruned: List<PrunedEntry>,
        val charsRemoved: Int,
    )

    // ---------- 内部 ----------

    private const val MARKER_ONLY = "…[pruned]…"
    private const val ELLIPSIS = "…"
    private const val PRUNED_EMPTY = ""

    /** 按码点下标取子串（不切坏代理对）。 */
    private fun substringByCodePoints(text: String, startCp: Int, endCp: Int): String {
        if (startCp < 0 || endCp < startCp) return ""
        val cpCount = measureChars(text)
        val start = startCp.coerceIn(0, cpCount)
        val end = endCp.coerceIn(start, cpCount)
        val startOffset = text.offsetByCodePoints(0, start)
        val endOffset = text.offsetByCodePoints(0, end)
        return text.substring(startOffset, endOffset)
    }
}
