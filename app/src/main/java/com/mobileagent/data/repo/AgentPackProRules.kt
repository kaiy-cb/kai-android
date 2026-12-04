package com.mobileagent.data.repo

/**
 * 会员专业内容包（`agent_pack_pro`）的同步规则 —— **纯逻辑**，便于单测。
 *
 * 契约：`docs/MEMBERSHIP-DESIGN-2026-10-28.md` §2.4。
 *
 * 为什么单独抽出来：这段逻辑决定"什么时候发请求、什么时候必须不发"，
 * 一旦写错就是全员重试风暴（服务端 403 每个心跳打一次）或会员永远拿不到内容。
 */
internal object AgentPackProRules {

    /** 与免费包同口径的 6 小时 TTL（包内 version 是主判据，TTL 只是兜底防频繁拉）。 */
    const val TTL_MS = 6 * 60 * 60 * 1000L

    /** 收到 403（非会员）后的冷却：**不能**按失败退避的指数曲线反复重试。 */
    const val FORBIDDEN_COOLDOWN_MS = 60 * 60 * 1000L

    /**
     * 是否应该向服务端拉取 pro 包。
     *
     * @param hasCache 本地是否有已安装的 pro 包（进程内）
     * @param fetchedAtMs 上次成功拉取时间（0 = 从没拉到）
     * @param blockedUntilMs 403 冷却截止时间（0 = 无冷却）
     */
    fun shouldFetch(
        hasCache: Boolean,
        fetchedAtMs: Long,
        blockedUntilMs: Long,
        now: Long,
    ): Boolean {
        if (blockedUntilMs > 0L && now < blockedUntilMs) return false
        if (!hasCache) return true
        if (fetchedAtMs <= 0L) return true
        return now - fetchedAtMs >= TTL_MS
    }

    /** 服务端返回的包是否"版本前进了"（不前进就只刷新时间戳，不重写缓存/不重新解析）。 */
    fun isNewerVersion(incoming: Int, cached: Int): Boolean = incoming > cached

    /** 403 之后的下一次可尝试时间。 */
    fun cooldownUntil(now: Long): Long = now + FORBIDDEN_COOLDOWN_MS
}
