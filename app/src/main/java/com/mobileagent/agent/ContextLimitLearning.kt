package com.mobileagent.agent

/**
 * 上下文窗口自动识别（2026-11-20 用户拍板）：
 *
 * 用户自配渠道（中转站/自建端点）的模型列表接口通常**不返回**上下文窗口
 * （OpenAI 兼容规范里没有这个字段，只有少数中转站会带 context_length），
 * 于是只能按兜底值跑：以前自定义渠道兜底 64K，长任务会过早压缩/裁历史。
 *
 * 上游报"超出上下文"时，绝大多数供应商会在错误里写出真实上限
 * （如 `This model's maximum context length is 131072 tokens`）。
 * 这里把数字读出来，交给上层写进该模型的窗口设置，之后就不用再猜。
 *
 * 纯函数、可单测；读不准时宁可返回 null（按老逻辑只压缩重试，不写盘）。
 */
internal const val MIN_LEARNABLE_WINDOW = 4_096
internal const val MAX_LEARNABLE_WINDOW = 4_194_304

/** 自动识别结果：应用到设置 / 只提示用户 / 不处理。 */
internal sealed interface ContextLimitLearning {
    /** 兜底值/接口值不准：直接写进该模型的窗口设置。 */
    data class Applied(val tokens: Int) : ContextLimitLearning

    /** 用户自己设过窗口：尊重用户设置，只提示建议值。 */
    data class SuggestOnly(val tokens: Int, val current: Int) : ContextLimitLearning

    data object None : ContextLimitLearning
}

/**
 * 从上游报错里读真实上下文窗口。读不到返回 null。
 *
 * 只认"上下文/窗口/长度"语境的数字，避免把 max_tokens(输出)、请求 id、字符数误当成窗口。
 */
internal fun parseContextLimitFromError(message: String?): Int? {
    val text = message.orEmpty()
    if (text.isBlank()) return null
    val candidates = CONTEXT_LIMIT_PATTERNS.mapNotNull { pattern ->
        pattern.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }
    return candidates.firstOrNull { it in MIN_LEARNABLE_WINDOW..MAX_LEARNABLE_WINDOW }
}

private val CONTEXT_LIMIT_PATTERNS: List<Regex> = listOf(
    // OpenAI / 多数中转站：This model's maximum context length is 131072 tokens.
    Regex("""maximum context length is\s*(\d{3,9})""", RegexOption.IGNORE_CASE),
    Regex("""max(?:imum)? context length (?:of |is )?(\d{3,9})""", RegexOption.IGNORE_CASE),
    // Anthropic：prompt is too long: 213456 tokens > 200000 maximum
    Regex("""tokens?\s*>\s*(\d{3,9})\s*maximum""", RegexOption.IGNORE_CASE),
    // Anthropic：input length and `max_tokens` exceed context limit: 200000 + 8192 > 202752
    Regex("""context limit[^\d]{0,24}(\d{3,9})""", RegexOption.IGNORE_CASE),
    // 通用：context window / context_length_exceeded 附近出现的上限数字
    Regex("""context (?:window|length)[^\d]{0,25}(\d{3,9})""", RegexOption.IGNORE_CASE),
    // "only supports 8192 input tokens" / "accepts up to 65536 tokens"
    Regex("""(?:supports?|accepts?|allows?)[^\d]{0,24}(\d{3,9})\s*(?:input )?tokens?""", RegexOption.IGNORE_CASE),
    // 中文上游：上下文长度上限 65536 / 上下文窗口最大 131072
    Regex("""上下文(?:长度|窗口)?[^\d]{0,12}(\d{3,9})"""),
)

/**
 * 决定怎么处理读到的窗口值。
 *
 * - 只往下调（报超限说明我们估大了；读到更大值不采信，避免报错场景下的数字误读把窗口拉高）；
 * - 用户在模型/渠道里手动设过 → 不覆盖，只提示；
 * - 数值与当前一致 → 不动（已经是真实值，可能只是历史确实超了）。
 */
internal fun decideContextLimitLearning(
    parsed: Int?,
    currentWindow: Int,
    manualSource: Boolean,
): ContextLimitLearning {
    val tokens = parsed ?: return ContextLimitLearning.None
    if (tokens !in MIN_LEARNABLE_WINDOW..MAX_LEARNABLE_WINDOW) return ContextLimitLearning.None
    if (tokens >= currentWindow) return ContextLimitLearning.None
    return if (manualSource) {
        ContextLimitLearning.SuggestOnly(tokens, currentWindow)
    } else {
        ContextLimitLearning.Applied(tokens)
    }
}

/** 窗口值来源是否属于"用户手动设置"（不能自动覆盖）。 */
internal fun isManualWindowSource(source: String?): Boolean = when (source) {
    "模型自定义", "该供应商设置", "手动设置" -> true
    else -> false
}
