package com.mobileagent.ui.chat

import com.mobileagent.agent.ToolCard

/**
 * 把**同一轮里连续的纯文字助手消息**合并成一个展示块（2026-11-03；2026-11-09 二次修正）。
 *
 * 用户要的呈现是「一段回答 → 这段的工具/命令 → 下一段回答 → …」，所以：
 * - **带工具调用的步骤绝不合并**，保持时间顺序独立成块（明细在正文下方展开）；
 * - 只有连续、同 live 状态、且都没有工具的纯文字步骤才合并（少几个重复标题）；
 * - live 步骤不和历史步骤合并（流式更新不能改历史块的 key/内容）。
 *
 * 约束：只合并**连续**的 [DisplayItem.AssistantMsg]（中间有用户消息/错误/提示就断开）。
 * 纯函数，方便单测（不要在这里碰 Compose / ViewModel）。
 */
internal fun mergeAssistantRuns(items: List<DisplayItem>): List<DisplayItem> {
    if (items.size < 2) return items
    val out = ArrayList<DisplayItem>(items.size)
    var index = 0
    while (index < items.size) {
        val current = items[index]
        if (current !is DisplayItem.AssistantMsg) {
            out += current
            index++
            continue
        }
        var end = index
        while (end + 1 < items.size && items[end + 1] is DisplayItem.AssistantMsg) {
            end++
        }
        if (end == index) {
            out += current
            index++
            continue
        }
        val run = items.subList(index, end + 1).filterIsInstance<DisplayItem.AssistantMsg>()
        // 2026-11-09 用户二次反馈：回答与工具调用要**按步骤交错**（一段回答 → 它的工具/命令 → 下一段回答 …），
        // 不能把所有回答先拼一起、所有工具再拼一起。只要这一段里出现工具，就保持每一步独立成块；
        // 纯文字步骤才合并（少几个重复标题，不影响顺序）。
        val hasTools = run.any { it.tools.isNotEmpty() }
        val sameLive = run.map { it.live }.distinct().size <= 1
        if (hasTools || !sameLive) {
            out += run
            index = end + 1
            continue
        }
        val thinking = run.mapNotNull { it.thinking?.takeIf(String::isNotBlank) }
            .joinToString("\n\n")
            .ifBlank { null }
        out += DisplayItem.AssistantMsg(
            key = "run-" + run.first().key,
            messageId = run.last().messageId,
            text = run.map { it.text }
                .filter { it.isNotBlank() }
                .joinToString("\n\n"),
            tools = run.flatMap { it.tools },
            live = run.any { it.live },
            thinking = thinking,
            thinkingLength = run.sumOf { it.thinkingLength },
            stats = run.mapNotNull { it.stats?.takeIf(String::isNotBlank) }.lastOrNull(),
            deliverables = run.flatMap { it.deliverables }.distinct(),
            evidenceImages = run.flatMap { it.evidenceImages }.distinct(),
        )
        index = end + 1
    }
    return out
}

/** 供测试/调试：合并后某一块包含的工具总数（保持工具顺序）。 */
internal fun mergedToolCount(item: DisplayItem): Int =
    (item as? DisplayItem.AssistantMsg)?.tools?.size ?: 0

/** 供测试：合并块里的工具列表（保持顺序）。 */
internal fun mergedTools(item: DisplayItem): List<ToolCard> =
    (item as? DisplayItem.AssistantMsg)?.tools.orEmpty()
