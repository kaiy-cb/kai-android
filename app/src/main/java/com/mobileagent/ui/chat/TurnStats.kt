package com.mobileagent.ui.chat

import com.mobileagent.data.db.MessageEntity
import com.mobileagent.data.db.MessageRole
import com.mobileagent.data.db.MessageRow
import com.mobileagent.llm.ModelPricing
import java.util.Locale

/**
 * 「这条回答花了多少」——每条回答下方那行用量信息的纯逻辑（可单测）。
 *
 * 汇总口径（一条回答 = 一条用户消息之后到用户下一条消息之前的全部步骤）：
 * - **输入/输出 token**：把这一轮每一步请求的 prompt/completion 相加。
 *   输入相加不是重复计算：每一步都真的把整段上下文重发给模型、也真的按那么多 token 计费；
 * - **缓存命中**：cached / input 的百分比（缓存价便宜，用户需要看到省了多少）；
 * - **花费**：按这一轮最终使用的模型计价（未知模型宁可不显示，也不瞎算）；
 * - **耗时**：LLM 生成耗时 + 工具执行耗时的合计（人工审批等待不算——那不是机器在干活）。
 *
 * 只挂在每轮**最后一条有正文的助手消息**上（中间步骤的用量属于过程，不属于回答）。
 */
object TurnStats {

    data class Summary(
        val inputTokens: Int,
        val outputTokens: Int,
        val cachedTokens: Int,
        val elapsedMs: Long,
        /** 本轮模型调用次数：多步任务输入大是因为「每步都重发整段上下文」，把次数亮出来用户才看得懂。 */
        val calls: Int = 1,
    )

    /**
     * 按轮聚合：返回「消息 id → 该轮用量文案」。
     * 没有用量数据的老消息不产生条目（界面就不显示那一行，也不留空占位）。
     */
    fun index(messages: List<MessageEntity>): Map<Long, String> = indexOf(
        messages.map {
            Entry(it.id, it.role, it.content, it.promptTokens, it.completionTokens, it.cachedTokens, it.elapsedMs, it.modelId)
        },
    )

    /**
     * 聊天页版（P0-8）：输入是轻量投影 [MessageRow]（不加载思考链正文）。
     * 只用到 id/role/content/用量字段，口径与 [index] 完全一致。
     */
    fun indexRows(messages: List<MessageRow>): Map<Long, String> = indexOf(
        messages.map {
            Entry(it.id, it.role, it.content, it.promptTokens, it.completionTokens, it.cachedTokens, it.elapsedMs, it.modelId)
        },
    )

    /** 聚合只需要这些字段：Entity / MessageRow 各自投影成它（小对象，不含大字符串拷贝）。 */
    private data class Entry(
        val id: Long,
        val role: String,
        val content: String,
        val promptTokens: Int?,
        val completionTokens: Int?,
        val cachedTokens: Int?,
        val elapsedMs: Long?,
        val modelId: String?,
    )

    private fun indexOf(messages: List<Entry>): Map<Long, String> {
        if (messages.isEmpty()) return emptyMap()
        val out = HashMap<Long, String>()
        var current = ArrayList<Entry>()
        fun finishTurn() {
            if (current.isEmpty()) return
            summarizeTurn(current)?.let { (id, line) -> out[id] = line }
            current = ArrayList()
        }
        for (m in messages) {
            if (m.role == MessageRole.USER && current.isNotEmpty()) finishTurn()
            current.add(m)
        }
        finishTurn()
        return out
    }

    /** @return (要挂在哪条消息下, 文案)；这一轮没有任何用量/耗时数据时返回 null */
    private fun summarizeTurn(turn: List<Entry>): Pair<Long, String>? {
        val target = turn.lastOrNull { it.role == MessageRole.ASSISTANT && it.content.isNotBlank() }
            ?: return null
        val assistantSteps = turn.filter { it.role == MessageRole.ASSISTANT }
        val toolSteps = turn.filter { it.role == MessageRole.TOOL }
        val usagePresent = assistantSteps.any { it.promptTokens != null || it.completionTokens != null }
        val input = assistantSteps.sumOf { it.promptTokens ?: 0 }
        val output = assistantSteps.sumOf { it.completionTokens ?: 0 }
        val cached = assistantSteps.sumOf { it.cachedTokens ?: 0 }
        val elapsed = assistantSteps.sumOf { it.elapsedMs ?: 0 } + toolSteps.sumOf { it.elapsedMs ?: 0 }
        if (!usagePresent && elapsed <= 0) return null
        val summary = Summary(
            inputTokens = input,
            outputTokens = output,
            cachedTokens = cached,
            elapsedMs = elapsed,
            calls = assistantSteps.size.coerceAtLeast(1),
        )
        val line = render(summary, usagePresent) ?: return null
        return target.id to line
    }

    fun render(summary: Summary, usagePresent: Boolean = true): String? {
        val parts = ArrayList<String>(4)
        // 多次调用放最前（2026-11-16 真机反馈「输入 2.44M」吓人）：把「为什么大」讲出来——
        // 大输入几乎总来自多步任务每步重发上下文，且大头是便宜 10 倍的缓存命中。
        if (usagePresent && summary.calls > 1) {
            parts.add("${summary.calls} 次调用")
        }
        if (usagePresent) {
            val pct = if (summary.cachedTokens > 0 && summary.inputTokens > 0) {
                // 一轮几十步累加后 cachedTokens 会到几千万，*100 超出 Int 会回绕成负数——
                // 真机出现过「缓存 -25%」（实际是 99%）。用 Long 算再夹到 0..100。
                (summary.cachedTokens.toLong() * 100 / summary.inputTokens)
                    .toInt()
                    .coerceIn(0, 100)
            } else {
                null
            }
            parts.add(
                if (pct != null) "输入 ${fmtTokens(summary.inputTokens)}（缓存 $pct%）"
                else "输入 ${fmtTokens(summary.inputTokens)}",
            )
            parts.add("输出 ${fmtTokens(summary.outputTokens)}")
        }
        // 2026-10-30 用户要求：对话里不显示花了多少钱（只显示时间/token）。
        // 金额仍可在「用量统计」页查看。
        if (summary.elapsedMs > 0) {
            parts.add("耗时 " + com.mobileagent.util.formatDuration(summary.elapsedMs))
        }
        return parts.joinToString(" · ").takeIf { it.isNotEmpty() }
    }

    /** 与大数字的习惯一致：千以上给一位小数（17.7k），百万给两位（1.05M）。 */
    fun fmtTokens(n: Int): String = when {
        n < 1_000 -> n.toString()
        n < 1_000_000 -> String.format(Locale.US, "%.1fk", n / 1_000.0)
        else -> String.format(Locale.US, "%.2fM", n / 1_000_000.0)
    }
}
