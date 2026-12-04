package com.mobileagent.agent

import com.mobileagent.data.repo.HistoryWindow

/**
 * 上下文预算与压缩阈值的**唯一口径**。
 *
 * 2026-11-02 用户拍板：**按“当前实际生效的窗口”×70% 压缩，不再有绝对 token 硬顶**——
 * 1M 窗口就到约 70 万才压缩，中转站只支持 27 万就约 18.9 万才压缩，用户手动设置的窗口同理。
 * （旧实现是 `min(窗口×档位比例, 92k)`，大窗口会先撞 9.2 万硬顶，看起来“才用一点点就压缩”。）
 *
 * 代价：大窗口模型的长任务每步可能发送数十万 token，成本显著上升——这是产品接受项。
 * 界面显示与主循环共用一个函数，避免公式再次漂移。
 */
object ContextBudget {

    /** 上游已报“上下文超限”时的兜底阈值上限（请求已被拒，尽快压缩恢复，不等常规 70% 线）。 */
    const val OVERFLOW_HEADROOM_TOKENS = 52_000

    /**
     * 压缩阈值（token）。
     *
     * @param ratio 常规压缩用 `AgentLevelSpec.compactRatio`（默认 0.70）；溢出兜底用 `overflowCompactRatio`
     * @param overflow 上游已经报超限时的兜底口径（保留 5.2 万上限，仅此一条保留硬顶）
     */
    fun thresholdTokens(contextWindow: Int, ratio: Double, overflow: Boolean): Int {
        val scaled = (contextWindow.coerceAtLeast(0) * ratio).toInt()
        return if (overflow) scaled.coerceAtMost(OVERFLOW_HEADROOM_TOKENS) else scaled
    }

    /** 界面展示用压缩线：与主循环同一公式，至少取历史预算下限，避免窗口很小时无意义。 */
    fun displayLimitTokens(contextWindow: Int, ratio: Double): Int =
        thresholdTokens(contextWindow, ratio, overflow = false)
            .coerceAtLeast(HistoryWindow.MIN_BUDGET_TOKENS)

    /**
     * 是否该自动压缩（2026-11-03 拆成纯函数，方便单测）。
     *
     * @param usedTokens 当前请求实际/估算的输入 token（历史 + system + 工具 schema）
     * @param lastCompactedSize 上一次压缩**之后**的请求体积；0 = 本任务还没压过
     *
     * 注意 [lastCompactedSize] 必须是“压缩后的体积”。曾经把“压缩前的体积”存进这里：
     * 第一次在 80% 压缩后，下一次要涨到 96%（80% × 1.2）才允许再压——
     * 用户看到圆环 80% 却一直不压缩，这是根因之一。
     */
    fun shouldAutoCompact(
        usedTokens: Int,
        contextWindow: Int,
        ratio: Double,
        autoCompact: Boolean,
        lastCompactedSize: Int,
    ): Boolean =
        autoCompact &&
            usedTokens > thresholdTokens(contextWindow, ratio, overflow = false) &&
            usedTokens > lastCompactedSize * AFTER_COMPACT_GROWTH

    /**
     * 下一次比较用的“上次压缩体积”：
     * - 真的压了 → 用**压缩后**的估算体积；这样只是涨回 70% 出头就会再次压缩；
     * - 没压 → 保持当前体积（避免同一位置反复重建/压缩）。
     */
    fun nextCompactionBaseline(compacted: Boolean, usedBefore: Int, estimateAfter: Int): Int =
        if (compacted) estimateAfter else maxOf(usedBefore, estimateAfter)

    /**
     * 上下文占用（token）的**唯一口径**：界面圆环与主循环压缩判断共用（2026-11-05）。
     *
     * 背景（用户反馈两个 bug）：
     * 1) 界面圆环显示的是「上次请求实际用量」（服务端 tokenizer 的准确值），而主循环判断压缩时
     *    只看本地估算；估算低估时会出现"圆环已经 80% 却不压缩"；
     * 2) 压缩把历史换成摘要后体积显著变小，但"上次请求实际用量"还是压缩前那个数，
     *    继续拿它显示/判断就会"压缩完还是 100%"。
     *
     * 所以两处都走这一个函数：取「仍然有效的上次实际值」与「本地估算」的较大者——
     * 既不会比实际值更乐观（不会漏压缩），也不会忽略新增的历史（估算是实时的）。
     * 调用方负责在压缩后把过时的实际值传 null（见 `ConversationRepository.promptUsageSnapshot`）。
     */
    fun usedTokens(lastPromptTokens: Int?, estimatedTokens: Int): Int =
        if (lastPromptTokens == null) estimatedTokens.coerceAtLeast(0)
        else maxOf(lastPromptTokens, estimatedTokens).coerceAtLeast(0)

    /**
     * 任务开局是否需要「先压缩再回复」（2026-11-04，换到更小窗口模型时）。
     *
     * [HistoryWindow.pickWithinBudget] 返回的 droppedCount>0 表示整段历史放不进当前窗口；
     * 此时直接发请求等于让模型只看最近一段（用户感知“失忆”）。主流 Agent 的做法是
     * 先压缩成摘要再正常回复；用户关闭自动压缩时尊重开关，退回“裁剪+提示”。
     */
    fun shouldPreCompactDroppedHistory(droppedCount: Int, autoCompact: Boolean): Boolean =
        autoCompact && droppedCount > 0

    /** 压缩后允许再涨多少倍才允许第二次压缩（防止摘要互相覆盖）。 */
    const val AFTER_COMPACT_GROWTH = 1.2
}
