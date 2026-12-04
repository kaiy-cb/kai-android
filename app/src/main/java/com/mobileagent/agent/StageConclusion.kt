package com.mobileagent.agent

/**
 * 阶段收口后的"最终结论"判定（2026-11-08 真机问题）：
 * 阶段预算到了、工具被收起后，模型有时只回一段"进度/我要继续/重试"的过程话，
 * 用户拿不到结论。这里用保守启发式识别这种过程话，触发一次"必须给最终结论"的补交。
 *
 * 只用于 stageClosed 后的最后一步，不会影响正常回答；拿不准时倾向放行（false）。
 */
object StageConclusion {

    private val PROGRESS_WORDS = listOf(
        "重试", "重新", "下一步", "继续", "推进", "开始第", "正在", "稍后", "再做", "接着做",
        "redoing", "retry", "next step", "proceed", "continue", "trying again",
    )

    private val CONCLUSION_WORDS = listOf(
        "结论", "判定", "总结", "结论是", "conclusion", "in summary", "verdict",
    )

    /** true = 看起来只是过程话（需要补一次最终结论）。 */
    fun looksLikeProgressOnly(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return true
        if (CONCLUSION_WORDS.any { t.contains(it, ignoreCase = true) }) return false
        // 报告很长时大概率已经有内容，不再强推（避免多花一次调用）
        if (t.length >= 800) return false
        return PROGRESS_WORDS.any { t.contains(it, ignoreCase = true) }
    }
}
