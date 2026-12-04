package com.mobileagent.data.repo

/**
 * 子代理服务端失败的重试策略（2026-11-03 第五轮，用户反馈“子代理老是服务端许可失败 / HTTP 502”）。
 *
 * 背景：派子代理前要向服务端申请 run 许可（run/start + run/check）。服务端高峰时会短暂 502/503，
 * 旧逻辑一次失败就直接把错误丢给模型，模型又反复重派 → 用户看到连续失败。
 *
 * 这里把“哪些错误值得重试、每次隔多久、失败后冷却多久”抽成纯函数，方便单测。
 */
internal object SubagentRetry {

    /** 一次派发最多尝试几次（含首次）。 */
    const val MAX_ATTEMPTS = 3

    /** 连续失败后暂停子代理的时长：避免模型在同一次任务里反复撞墙。 */
    const val COOLDOWN_MS = 60_000L

    /** 判断错误是否可能是瞬时服务端/网络问题（值得自动重试）。 */
    fun isTransientMessage(message: String): Boolean {
        val msg = message.lowercase()
        if (msg.isBlank()) return false
        return msg.contains("http 500") ||
            msg.contains("http 502") ||
            msg.contains("http 503") ||
            msg.contains("http 504") ||
            msg.contains("服务器忙") ||
            msg.contains("service unavailable") ||
            msg.contains("bad gateway") ||
            msg.contains("gateway timeout") ||
            msg.contains("timeout") ||
            msg.contains("timed out") ||
            msg.contains("failed to connect") ||
            msg.contains("connect timed out") ||
            msg.contains("connection reset") ||
            msg.contains("unexpected end of stream") ||
            msg.contains("stream was reset")
    }

    /** 第 attempt 次失败后的等待时长（attempt 从 0 开始，不含首次）。 */
    fun backoffMs(attempt: Int): Long = when (attempt.coerceAtLeast(0)) {
        0 -> 700L
        1 -> 1_600L
        else -> 2_600L
    }

    /** 冷却期剩余毫秒；0 = 可以再派子代理。 */
    fun cooldownRemainingMs(busyUntilMs: Long, nowMs: Long): Long =
        (busyUntilMs - nowMs).coerceAtLeast(0L)
}
