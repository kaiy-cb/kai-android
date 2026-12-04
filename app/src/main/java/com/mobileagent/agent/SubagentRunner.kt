package com.mobileagent.agent

import com.mobileagent.llm.LlmMessage
import com.mobileagent.llm.LlmToolCall
import com.mobileagent.llm.LlmToolDef
import com.mobileagent.llm.Role
import com.mobileagent.tools.ToolResult

/**
 * 子代理核心循环（spawn_agent 工具的引擎，纯逻辑、可单测）。
 *
 * 在主对话之外跑一条**独立消息链**——看不到主对话的历史、写不回主对话，
 * 只有 [maxSteps] 步、只带只读工具，跑完**只把最终文本摘要**交回主循环。
 * 对齐 Claude Code 的 Task tool：几十条中间工具消息不占主上下文。
 *
 * @param callModel 发一轮请求（真实实现走 LlmDispatcher.streamChat；单测注入假模型）
 * @param runTool   执行一次工具调用（真实实现只放行只读子集并回绝其他；单测注入假工具）
 * @param truncate  工具结果回灌前的截断（与主循环同一套，防止一步吃光上下文）
 */
class SubagentRunner(
    private val maxSteps: Int = DEFAULT_MAX_STEPS,
    /** 子代理自己的上下文预算（tokens；0 = 不限制）。超预算会丢掉最早的中间轮次。 */
    private val maxContextTokens: Int = 0,
    private val callModel: suspend (messages: List<LlmMessage>, tools: List<LlmToolDef>) -> Reply,
    private val runTool: suspend (call: LlmToolCall) -> ToolResult,
    private val truncate: (String) -> String = { it },
    /**
     * 超预算时把早期过程压缩成摘要的回调（null = 只做丢弃式裁剪）。
     * 与主对话的自动压缩同思路：先压缩，压缩失败才丢最旧的轮次。
     */
    private val compact: (suspend (transcript: String) -> String?)? = null,
) {

    /** 一轮模型回复（从 StreamEvent.Completed 提取）。 */
    data class Reply(
        val text: String,
        val toolCalls: List<LlmToolCall>,
        val usage: Usage = Usage(),
    )

    /** token 用量（每次请求的输入/输出/缓存；输入是"每次请求的完整 prompt"，直接相加即实际计费量）。 */
    data class Usage(
        val promptTokens: Int = 0,
        val completionTokens: Int = 0,
        val cachedTokens: Int = 0,
    ) {
        operator fun plus(other: Usage) = Usage(
            promptTokens + other.promptTokens,
            completionTokens + other.completionTokens,
            cachedTokens + other.cachedTokens,
        )
    }

    data class Outcome(
        val summary: String,
        val steps: Int,
        val toolCalls: Int,
        val hitStepLimit: Boolean,
        val usage: Usage,
        /** 2026-11-19：超时/中断时为 true——summary 是"强制收尾"回收的部分进展，不是完整结论。 */
        val partial: Boolean = false,
    ) {
        /** 回给主模型/工具卡的文本：一行元信息 + 摘要正文。 */
        fun render(): String = buildString {
            append("子代理结束（").append(steps).append(" 步 / ").append(toolCalls).append(" 次工具调用")
            if (hitStepLimit) append("，已达步数上限")
            if (partial) append("，时间预算用尽强制收尾")
            if (usage.promptTokens > 0 || usage.completionTokens > 0) {
                append("；用量 输入 ").append(fmtTokens(usage.promptTokens))
                    .append(" / 输出 ").append(fmtTokens(usage.completionTokens))
                    .append(" tokens")
            }
            append("）：\n")
            append(summary.ifBlank { "（子代理没有给出文字结论）" })
        }
    }

    /**
     * 运行进度快照（2026-11-19 超时强制收尾用）。
     *
     * 背景（真实用户反馈）：子代理跑 10 分钟界面无动静，放置不管最后只拿到
     * "代理超时，已放弃等待"——**已产出的部分成果全部丢弃**。现在 runner 每步把
     * 进度写到这里；外层 withTimeoutOrNull 触发后从这里回收"已跑 N 步 + 最新产出"，
     * 构造成 partial Outcome 交回主 Agent（可用可重跑，但不再是白跑）。
     *
     * 并发语义：单协程写（run 循环）、超时方读；字段用 @Volatile 保证可见性。
     */
    class Progress {
        @Volatile var steps = 0
        @Volatile var toolCalls = 0
        @Volatile var lastAssistantText = ""
    }

    /**
     * 跑完整个子任务。返回的 [Outcome.summary] 是唯一交给主循环的东西。
     * [progress] 每步更新（可空）；超时方在取消后读取回收部分进展。
     */
    suspend fun run(
        systemPrompt: String,
        task: String,
        toolDefs: List<LlmToolDef>,
        progress: Progress? = null,
    ): Outcome {
        val messages = ArrayList<LlmMessage>(maxSteps * 3 + 2)
        messages.add(LlmMessage(Role.SYSTEM, systemPrompt))
        messages.add(LlmMessage(Role.USER, task))
        var usage = Usage()
        var toolCallCount = 0
        var steps = 0
        var lastAssistantText = ""

        while (steps < maxSteps) {
            steps++
            // 子代理上下文预算：超了就把最早的中间轮次丢掉（任务目标与最新进展保留）
            ensureContextBudget(messages)
            val reply = callModel(messages, toolDefs)
            usage += reply.usage
            if (reply.text.isNotBlank()) lastAssistantText = reply.text
            // 2026-11-19 超时强制收尾：每步同步进度，取消后外层从这里回收部分成果。
            if (progress != null) {
                progress.steps = steps
                progress.lastAssistantText = lastAssistantText
            }
            messages.add(
                LlmMessage(Role.ASSISTANT, reply.text.ifBlank { null }, toolCalls = reply.toolCalls),
            )
            if (reply.toolCalls.isEmpty()) {
                return Outcome(
                    summary = reply.text.trim(),
                    steps = steps,
                    toolCalls = toolCallCount,
                    hitStepLimit = false,
                    usage = usage,
                )
            }
            for (call in reply.toolCalls) {
                toolCallCount++
                if (progress != null) progress.toolCalls = toolCallCount
                val result = runTool(call)
                messages.add(
                    LlmMessage(
                        Role.TOOL,
                        truncate(result.output),
                        toolCallId = call.id,
                        toolName = call.name,
                    ),
                )
            }
        }

        // 到步数上限：给模型一次**不带工具**的收尾机会，让「查到了什么」一定落成文字。
        // 否则主循环拿到的可能只有半截探索（"让我再看看…"），子代理等于白跑。
        val wrapUp: Reply? = try {
            callModel(
                messages + LlmMessage(
                    Role.USER,
                    "已达到探索步数上限（$maxSteps 步），不要再调用工具，直接把你目前查到的关键结果总结成一段话。",
                ),
                emptyList(),
            )
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            null
        }
        wrapUp?.let { usage += it.usage }
        val summary = wrapUp?.text?.trim()?.takeIf { it.isNotBlank() } ?: lastAssistantText.trim()
        return Outcome(
            summary = summary,
            steps = steps,
            toolCalls = toolCallCount,
            hitStepLimit = true,
            usage = usage,
        )
    }

    /**
     * 控制自己的上下文预算：优先把早期过程**压缩成摘要**（保留任务目标与最近进展），
     * 压缩不可用/失败时才退回"丢掉最早轮次"。
     */
    private suspend fun ensureContextBudget(messages: MutableList<LlmMessage>) {
        if (maxContextTokens <= 0) return
        repeat(4) {
            if (messages.size <= 3 || estimateTokens(messages) <= maxContextTokens) return
            val beforeSize = messages.size
            if (tryCompact(messages)) {
                // 压缩完还超预算：再压一次（摘要可压缩摘要），但不无限循环
                return@repeat
            }
            if (!dropOldestRound(messages)) return
            if (messages.size >= beforeSize) return
        }
    }

    /** 把最早的若干轮压成一条「已压缩的早期过程」消息；成功返回 true。 */
    private suspend fun tryCompact(messages: MutableList<LlmMessage>): Boolean {
        val summarizer = compact ?: return false
        val assistantIndices = messages.indices.filter { messages[it].role == Role.ASSISTANT }
        if (assistantIndices.isEmpty()) return false
        // 尽量保留最近两轮；只剩两轮时压掉第一轮之前的全部过程
        var cut = if (assistantIndices.size >= 2) assistantIndices[assistantIndices.size - 2] else -1
        if (cut <= 2) cut = assistantIndices.last()
        if (cut <= 2) return false
        val dropped = messages.subList(2, cut).toList()
        if (dropped.isEmpty()) return false
        // 摘要可压缩摘要：把上一条压缩标记也算进新的转录
        val existing = dropped.firstOrNull()
            ?.takeIf { it.role == Role.USER && it.content.orEmpty().startsWith(COMPACTED_MARKER) }
            ?.content.orEmpty()
        val transcript = buildCompactionTranscript(existing, dropped)
        val summary = runCatching { summarizer(transcript) }.getOrNull()?.trim()
        if (summary.isNullOrBlank()) return false
        val keptTail = messages.subList(cut, messages.size).toList()
        val compacted = ArrayList<LlmMessage>(keptTail.size + 3)
        compacted.add(messages[0])
        compacted.add(messages[1])
        compacted.add(
            LlmMessage(
                Role.USER,
                COMPACTED_MARKER + "\n" + summary + "\n（以上是已压缩的早期过程；以最近的过程和结论为准）",
            ),
        )
        compacted.addAll(keptTail)
        messages.clear()
        messages.addAll(compacted)
        return true
    }

    /** 压缩不可用时的兜底：丢掉最早的轮次，只留最近一轮。 */
    private fun dropOldestRound(messages: MutableList<LlmMessage>): Boolean {
        var cut = -1
        for (i in messages.size - 1 downTo 2) {
            if (messages[i].role == Role.ASSISTANT) {
                cut = i
                break
            }
        }
        // 只剩最近一轮（assistant 在 2 号位）：再切就等于没切
        if (cut <= 2) return false
        val kept = ArrayList<LlmMessage>(messages.size - cut + 2)
        kept.add(messages[0])
        kept.add(messages[1])
        kept.addAll(messages.subList(cut, messages.size))
        messages.clear()
        messages.addAll(kept)
        return true
    }

    /** 把要压缩的消息转成给摘要模型的转录（保留路径/命令/报错要点，首尾都留）。 */
    private fun buildCompactionTranscript(existingSummary: String, dropped: List<LlmMessage>): String = buildString {
        val oneLine = Regex("\\s+")
        fun clip(text: String, head: Int, tail: Int): String {
            val body = text.replace(oneLine, " ").trim()
            return if (body.length <= head + tail) body else body.take(head) + " … " + body.takeLast(tail)
        }
        if (existingSummary.isNotBlank()) {
            appendLine("## 此前的压缩摘要")
            appendLine(existingSummary.removePrefix(COMPACTED_MARKER).trim())
            appendLine()
        }
        appendLine("## 需要压缩的早期过程")
        dropped.forEach { m ->
            when (m.role) {
                Role.ASSISTANT -> {
                    m.content?.takeIf { it.isNotBlank() }?.let { appendLine("助手: " + clip(it, 200, 120)) }
                    m.toolCalls.forEach { call ->
                        appendLine("  [调用] " + call.name + "(" + call.arguments.replace(oneLine, " ").take(160) + ")")
                    }
                }

                Role.TOOL -> {
                    val name = m.toolName ?: "unknown"
                    appendLine("工具结果($name): " + clip(m.content.orEmpty(), 200, 260))
                }

                Role.USER -> m.content?.takeIf { it.isNotBlank() }?.let { appendLine("用户: " + clip(it, 200, 120)) }
                else -> Unit
            }
        }
    }

    /** 估算当前消息列表的 token（与主循环同一套估算器）。 */
    private fun estimateTokens(messages: List<LlmMessage>): Int = messages.sumOf { m ->
        val text = buildString {
            append(m.content.orEmpty())
            m.toolCalls.forEach { call ->
                append(call.name).append(' ').append(call.arguments)
            }
        }
        com.mobileagent.util.TokenEstimator.estimate(text)
    }

    companion object {
        /**
         * 子代理步数上限：够"调研 + 起草"一次做完；主 Agent 仍负责落盘/构建/验收。
         * 2026-10-27 用户要求「多代理 + 长任务编排」：15 → 25。
         */
        const val DEFAULT_MAX_STEPS = 25

        /**
         * 时间预算钳制（2026-11-19，用户拍板"任务要设时间限制，到点强制收尾"）：
         * spawn_agent / spawn_agents 的 timeout_sec 参数统一走这里——
         * 太短没意义（模型首字节就要几十秒）、太长等于没限制（10 分钟无动静的真实用户投诉）。
         */
        fun clampTimeoutSec(requested: Double?, defaultSec: Long): Long {
            val v = requested?.toLong() ?: return defaultSec
            return v.coerceIn(60L, 1800L)
        }

        /**
         * 超时强制收尾 Outcome：从 [Progress] 回收"已跑 N 步 + 最新产出"，
         * 标记 partial——主 Agent 拿到的是部分进展（可用可重跑），不再是白跑+纯失败。
         */
        fun forceWrapOutcome(progress: Progress?, timeoutSec: Long): Outcome = Outcome(
            summary = buildString {
                append("时间预算（").append(timeoutSec).append(" 秒）用尽，已强制收尾。")
                if (progress != null && (progress.steps > 0 || progress.toolCalls > 0)) {
                    append("中断前已执行 ").append(progress.steps).append(" 步 / ")
                        .append(progress.toolCalls).append(" 次工具调用。")
                    val t = progress.lastAssistantText.trim()
                    if (t.isNotEmpty()) {
                        append("\n中断前的最新产出（可供参考或在此基础上续做）：\n")
                        append(t.take(2000))
                    }
                } else {
                    append("（尚未产出可回收的内容；建议拆小任务或稍后重试）")
                }
            },
            steps = progress?.steps ?: 0,
            toolCalls = progress?.toolCalls ?: 0,
            hitStepLimit = false,
            usage = Usage(),
            partial = true,
        )

        /** 压缩后的早期过程标记（也用于识别"摘要可再压缩"）。 */
        const val COMPACTED_MARKER = "【已压缩的早期过程（摘要）】"

        private fun fmtTokens(n: Int): String =
            if (n < 1000) {
                n.toString()
            } else {
                String.format(java.util.Locale.US, "%.1fk", n / 1000.0)
            }
    }
}
