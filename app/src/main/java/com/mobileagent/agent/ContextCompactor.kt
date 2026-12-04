package com.mobileagent.agent

import com.mobileagent.data.db.MessageRole
import com.mobileagent.data.repo.ConversationRepository
import com.mobileagent.data.settings.SettingsRepository
import com.mobileagent.llm.LlmMessage
import com.mobileagent.llm.Role
import com.mobileagent.llm.openai.OpenAiClient
import com.mobileagent.util.TokenEstimator
import com.mobileagent.util.headTailClip
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 上下文压缩：把较早的对话归纳成一段交接摘要（参考 Codex 的 compact 思路），
 * 摘要存入会话并在后续请求中注入，从而在长任务中控制上下文体积。
 */
@Singleton
class ContextCompactor @Inject constructor(
    private val client: com.mobileagent.llm.LlmDispatcher,
    private val conversations: ConversationRepository,
    private val settings: SettingsRepository,
) {

    data class CompactionResult(
        val summarisedCount: Int,
        val summaryPreview: String,
    )

    /**
     * 压缩提示词：**云端优先**（`context.compact`，内容包热更）；拿不到时用一句中性兜底。
     * 2026-11-04：完整正文从 APK 搬到云端，防止拆包学习摘要方法论。
     */
    private val summaryPrompt: String
        get() = CloudText.text(
            "context.compact",
            "压缩上下文：为接续此任务的 AI 生成交接摘要，覆盖用户目标/进度与决策/关键文件路径/命令与报错/待办/下一步；直接输出中文摘要正文。",
        )

    /**
     * 估算当前会话发送给模型的 token 数。
     *
     * 带窗口一起传：否则这里算的是"没裁剪的全量历史"，而真正发出去的是"按预算裁过的"，
     * 两边数字对不上——压缩阈值就会误判（明明发得下却判定该压缩，或者反过来）。
     */
    suspend fun estimateTokens(conversationId: Long): Int {
        val window = runCatching { settings.effectiveContextWindow() }.getOrDefault(0)
        val history = conversations.toLlmMessages(conversationId, contextWindow = window)
        return TokenEstimator.estimateMessages(history.messages)
    }

    /**
     * 压缩指定会话：保留最近一小段原文（**按 token 预算，不按固定条数**），其余归纳为摘要。
     * 已有的旧摘要会参与再次压缩（摘要可压缩摘要）。
     *
     * @param keepTail 最多保留最近多少条原文（默认 12；用户手动压缩用更小的 6）。
     *                 真正保留几条由 [keepTailTokenBudget] 决定，避免"尾部几条超长工具输出
     *                 导致压缩后体积几乎不降"（用户反馈：压缩完占用还是 100%）。
     */
    suspend fun compact(
        conversationId: Long,
        keepTail: Int = DEFAULT_KEEP_TAIL_MESSAGES,
    ): Result<CompactionResult> = runCatching {
        // 辅助请求也走多渠道切换：主渠道挂了不该让压缩（进而整个长任务）直接失败
        val routes = settings.failoverRoutes()
        if (routes.isEmpty()) throw IllegalStateException("尚未配置模型，无法压缩")
        val all = conversations.listMessages(conversationId)
        val conversation = conversations.getConversation(conversationId)
        // 只把**还没进摘要**的消息送去压缩：旧实现每次都把已被摘要覆盖的消息再拼一遍，
        // 反复压缩时转录翻倍（白烧 token），且摘要里有重复内容。
        val summaryUpTo = conversation?.summaryUpToMessageId ?: 0L
        val summarisable = all.filter {
            it.id > summaryUpTo &&
                (it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT || it.role == MessageRole.TOOL)
        }
        // 2026-11-05 修复：旧实现要求 size > keepTail + 2（≈14 条）才压。满上下文时如果
        // 只有少数几条超大工具输出/长回复，压缩会被判"消息太少"直接拒绝 → 用户看到
        // "到了 100%、也提示压缩了，但占用纹丝不动"。现在只要求 ≥2 条（1 条进摘要、1 条留原文），
        // 压缩多少由 token 预算决定。
        if (summarisable.size < MIN_SUMMARISABLE_MESSAGES) {
            throw IllegalStateException("消息太少（${summarisable.size} 条），无需压缩")
        }
        val window = runCatching { settings.effectiveContextWindow() }.getOrDefault(0)
        val plan = planCompaction(
            roles = summarisable.map { it.role },
            costs = summarisable.map { messageCost(it) },
            contextWindow = window,
            maxKeep = keepTail,
        )
        val upTo = summarisable[plan.keepStart - 1]
        val toSummarise = summarisable.filter { it.id <= upTo.id }

        val transcript = buildCompactionTranscript(
            summary = conversation?.summary,
            messages = toSummarise,
            toolCallsOf = { conversations.parseToolCalls(it) },
        )

        val raw = com.mobileagent.llm.ChannelFailoverRunner.run(routes) { route ->
            client.complete(
                route.config,
                listOf(
                    LlmMessage(Role.SYSTEM, summaryPrompt),
                    LlmMessage(Role.USER, "以下是需要压缩的历史对话：\n\n$transcript"),
                ),
            ).getOrThrow()
        }
        // 摘要正文也要有上限：模型偶尔会把历史复述一遍（摘要比原文还长 = 压缩白做）。
        val summary = boundCompactionSummary(raw.trim())
        conversations.saveSummary(conversationId, summary, upTo.id)
        conversations.addNoticeMessage(conversationId, CompactionNotice.text(toSummarise.size, plan.keepCount))
        CompactionResult(toSummarise.size, summary.take(150))
    }

    /** 单条消息的估算体积（与 [com.mobileagent.data.repo.HistoryWindow] 同口径：正文 + 工具调用 + 图片 + 固定开销）。 */
    private fun messageCost(m: com.mobileagent.data.db.MessageEntity): Int =
        TokenEstimator.estimate(m.content) +
            TokenEstimator.estimate(m.toolCallsJson.orEmpty()) +
            conversations.parseImages(m).size * IMAGE_TOKEN_ESTIMATE +
            PER_MESSAGE_OVERHEAD
}

// ==================================================================================
// 压缩计划（纯函数，可单测）
// ==================================================================================

/** 压缩后保留最近原文的 token 预算上限（窗口的 12%，下限 3k、上限 6 万）。 */
internal const val KEEP_TAIL_BUDGET_RATIO = 0.12
internal const val KEEP_TAIL_BUDGET_MIN_TOKENS = 3_000
internal const val KEEP_TAIL_BUDGET_MAX_TOKENS = 60_000

/** 窗口未知时的尾窗预算（与 [com.mobileagent.data.settings] 的小窗口默认值同量级）。 */
internal const val KEEP_TAIL_BUDGET_UNKNOWN_WINDOW = 16_000

/** 保留区至少留几条原文：1 条即可（切点会回溯到工具调用所属 assistant，保证成对）。 */
internal const val KEEP_TAIL_MIN_MESSAGES = 1

/** 少于 2 条可压缩消息时没有压缩空间（1 条进摘要、1 条留原文）。 */
internal const val MIN_SUMMARISABLE_MESSAGES = 2

/** 摘要正文的 token 上限：超过就首尾截断，防"摘要比原文还长"。 */
internal const val MAX_SUMMARY_TOKENS = 4_000
internal const val DEFAULT_KEEP_TAIL_MESSAGES = 12

private const val SUMMARY_HEAD_CHARS = 2_800
private const val SUMMARY_TAIL_CHARS = 1_200

/** 图片固定按 ~1500 token/张估（与 HistoryWindow/TokenEstimator 同口径）。 */
internal const val IMAGE_TOKEN_ESTIMATE = 1_500

/** 每条消息的固定开销（role/分隔符），与 TokenEstimator.estimateMessages 保持一致。 */
private const val PER_MESSAGE_OVERHEAD = 8

/**
 * 压缩完成后写入聊天流的持久提示。
 *
 * 除了给用户看，它还是「上次请求实际用量已作废」的**持久标记**：
 * `promptTokens` 记录在压缩之前的那条 assistant 消息上，压缩后历史已换成摘要+尾窗，
 * 那个数字不再代表当前上下文。`ConversationRepository.promptUsageSnapshot` 用它判断是否过时，
 * 否则界面会一直显示压缩前的 100%/80%（用户反馈的第二个 bug）。
 */
object CompactionNotice {

    const val PREFIX = "上下文已压缩"

    fun text(summarisedCount: Int, keptCount: Int): String =
        "$PREFIX：$summarisedCount 条消息归纳为摘要（保留最近 $keptCount 条原文）"
}

/**
 * 压缩计划（纯函数产物）：切点、进摘要/留原文的条数与保留区 token 体量。
 */
internal data class CompactionPlan(
    /** 保留区起点下标（该下标之前的消息进摘要；至少为 1） */
    val keepStart: Int,
    /** 保留最近的原文条数 */
    val keepCount: Int,
    /** 进摘要的消息条数 */
    val summariseCount: Int,
    /** 保留区估算 token（压缩后"历史尾部"还剩多少） */
    val keepTokens: Int,
)

/** 压缩后保留最近原文的 token 预算。 */
internal fun keepTailTokenBudget(contextWindow: Int): Int {
    if (contextWindow <= 0) return KEEP_TAIL_BUDGET_UNKNOWN_WINDOW
    return (contextWindow * KEEP_TAIL_BUDGET_RATIO).toInt()
        .coerceIn(KEEP_TAIL_BUDGET_MIN_TOKENS, KEEP_TAIL_BUDGET_MAX_TOKENS)
}

/**
 * 按 token 预算决定"保留最近几条原文"（纯函数，可单测）。
 *
 * 旧实现只按**固定条数**（12 条）保留：尾部如果堆着几条超大工具输出，压缩后体积
 * 几乎不降（用户看到"压缩完还是 100%"）。这里从最新往回累加，超出预算就停，
 * 同时保证至少 [minKeep] 条、至多 [maxKeep] 条。
 *
 * @param costs 每条可压缩消息的估算 token，**时间升序**（最后一个是最近一条）
 */
internal fun compactionKeepTailCount(
    costs: List<Int>,
    tailBudget: Int,
    minKeep: Int,
    maxKeep: Int,
): Int {
    if (costs.isEmpty()) return 0
    val cap = maxKeep.coerceIn(0, costs.size)
    val floor = minKeep.coerceIn(0, cap).coerceAtLeast(if (cap > 0) 1 else 0)
    var used = 0
    var kept = 0
    var index = costs.size - 1
    while (index >= 0 && kept < cap) {
        val next = used + costs[index].coerceAtLeast(0)
        // 还在"必须保留"的数量里 → 不管预算都要留；之后按预算停
        if (kept >= floor && next > tailBudget) break
        used = next
        kept++
        index--
    }
    return kept.coerceIn(0, costs.size)
}

/**
 * 计算一次压缩的完整计划（纯函数，可单测）。
 *
 * 关键修复（2026-11-05）：
 * 1) 保留区**按 token 预算**而不是条数 → 压缩后体积真的显著下降；
 * 2) 只要求 ≥2 条可压缩消息 → 满上下文但消息条数少时也能压（旧实现直接拒绝）；
 * 3) 切点仍走 [compactionCutoffIndex]：绝不落在 TOOL 上（工具调用与结果成对）。
 */
internal fun planCompaction(
    roles: List<String>,
    costs: List<Int>,
    contextWindow: Int,
    maxKeep: Int,
): CompactionPlan {
    require(roles.size == costs.size) { "roles/costs 数量不一致" }
    require(roles.size >= MIN_SUMMARISABLE_MESSAGES) {
        "消息太少（${roles.size} 条），无需压缩"
    }
    val keepCount = compactionKeepTailCount(
        costs = costs,
        tailBudget = keepTailTokenBudget(contextWindow),
        minKeep = KEEP_TAIL_MIN_MESSAGES,
        maxKeep = maxKeep,
    )
    // compactionCutoffIndex 的参数语义是"额外保留 keepCount 条"，所以传 keepCount-1；
    // 它会自动把切点从 TOOL 回溯到对应的 assistant（保证调用与结果成对留在保留区）。
    val keepStart = compactionCutoffIndex(roles, keepTail = (keepCount - 1).coerceAtLeast(0))
        .coerceAtLeast(1)
    val actualKeep = roles.size - keepStart
    return CompactionPlan(
        keepStart = keepStart,
        keepCount = actualKeep,
        summariseCount = keepStart,
        keepTokens = costs.drop(keepStart).sum(),
    )
}

/**
 * 摘要正文上限（纯函数，可单测）：正常摘要原样返回；超长则保留开头（目标/进度）与
 * 结尾（最新进展/下一步），中间截断。模型偶尔会复述历史，导致"摘要比原文还长"。
 */
internal fun boundCompactionSummary(raw: String): String {
    val trimmed = raw.trim()
    if (TokenEstimator.estimate(trimmed) <= MAX_SUMMARY_TOKENS) return trimmed
    return headTailClip(trimmed, SUMMARY_HEAD_CHARS, SUMMARY_TAIL_CHARS)
}

/**
 * 压缩用的历史转录（纯函数，可单测）。
 *
 * 2026-10 审计 P2-10 / Wave2-A：以前每条消息只 `take(400)` 纯截断，且丢掉工具调用的参数——
 * 长任务压缩后模型拿不到"当时跑的什么命令/哪条路径/成功失败"，只能重复劳动。
 * 现在：结构化事实（工具名 + 关键参数 + 成败 + 结果摘要），且正文用**首尾截断**：
 * 用户/助手的开头（目标/结论）与结尾（最新进展/结论）都保留；
 * 工具结果失败时**保留尾部**（报错与退出码通常在最后几行）。
 */
internal fun buildCompactionTranscript(
    summary: String?,
    messages: List<com.mobileagent.data.db.MessageEntity>,
    toolCallsOf: (com.mobileagent.data.db.MessageEntity) -> List<com.mobileagent.llm.LlmToolCall>,
): String = buildString {
    val oneLine = Regex("\\s+")
    summary?.takeIf { it.isNotBlank() }?.let {
        appendLine("## 此前的摘要")
        appendLine(it)
        appendLine()
    }
    appendLine("## 本次需要压缩的对话")
    messages.forEach { m ->
        val body = m.content.replace(oneLine, " ").trim()
        when (m.role) {
            MessageRole.USER -> if (body.isNotBlank()) {
                appendLine("用户: " + com.mobileagent.util.headTailClip(body, HEAD_CHARS, TAIL_CHARS))
            }

            MessageRole.ASSISTANT -> {
                if (body.isNotBlank()) {
                    appendLine("助手: " + com.mobileagent.util.headTailClip(body, HEAD_CHARS, TAIL_CHARS))
                }
                toolCallsOf(m).forEach { call ->
                    appendLine("  [调用] " + call.name + "(" + call.arguments.replace(oneLine, " ").take(180) + ")")
                }
            }

            MessageRole.TOOL -> {
                val name = m.toolName ?: "unknown"
                val ok = when (m.toolOk) {
                    true -> "成功"
                    false -> "失败"
                    null -> "未知"
                }
                if (body.isNotBlank()) {
                    // 失败结果保留尾部（退出码/报错/路径常在后几行），成功结果首尾均匀保留
                    val clipped = if (m.toolOk == false) {
                        com.mobileagent.util.headTailClip(body, headChars = 120, tailChars = 300)
                    } else {
                        com.mobileagent.util.headTailClip(body, HEAD_CHARS, TAIL_CHARS)
                    }
                    appendLine("工具结果($name, $ok): " + clipped)
                }
            }

            else -> Unit
        }
    }
}

/** 压缩转录里单条正文的首/尾保留字符数（首尾各 300：目标与最新进展都不丢）。 */
private const val HEAD_CHARS = 300
private const val TAIL_CHARS = 300

/**
 * 计算压缩的**保留区起点**（纯函数，可单测；复审 P2）。
 *
 * 旧实现直接取 `size - keepTail - 1`，切点可能落在 TOOL 上：保留区以孤立 tool_result 开头
 * （[sanitizeToolPairing] 会把它丢掉），摘要里又只有 assistant 的 tool_calls、没有结果。
 * 这里若切点落在 TOOL，就向前回溯到"那次工具调用所属的 assistant"之前，
 * 保证 assistant(tool_calls) 与其全部结果要么都在摘要里、要么都留在保留区。
 *
 * @param roles 按时间升序的可压缩消息角色（USER/ASSISTANT/TOOL；不含 SYSTEM）
 * @return 保留区起始下标（该下标之前的消息进摘要；至少为 1，避免摘要为空）
 */
internal fun compactionCutoffIndex(roles: List<String>, keepTail: Int): Int {
    if (roles.isEmpty()) return 0
    var keepStart = (roles.size - keepTail - 1).coerceIn(1, roles.size - 1)
    // 保留区第一条是 TOOL → 切点在工具结果中间：往前退，直到第一条不是 TOOL（即 assistant）
    while (keepStart > 1 && roles[keepStart] == MessageRole.TOOL) keepStart--
    return keepStart
}
