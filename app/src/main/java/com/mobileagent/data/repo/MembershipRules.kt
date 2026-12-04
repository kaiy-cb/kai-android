package com.mobileagent.data.repo

import com.mobileagent.data.remote.KaiAccountClient
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * 会员判定的**纯逻辑**（可单测，不碰网络/系统时钟）。
 *
 * 契约：`docs/MEMBERSHIP-DESIGN-2026-10-28.md` §2.2。
 *
 * 安全边界（必须诚实）：这里的判定只影响**本地体验**（档位是否可选、UI 是否置灰）。
 * 真正的付费内容（pro 内容包）与到期判定在服务端，改客户端拿不到东西。
 */
internal object MembershipRules {

    /**
     * 会员状态的本地新鲜期。
     *
     * 与权益快照同口径（服务端快照 300s）：过期即视为不可用，**不拿旧数据续命**——
     * "离线也能继续用会员"正是破解者最想要的行为。
     */
    const val MEMBERSHIP_TTL_MS = 300_000L

    /** 快照是否在新鲜期内（fetchedAt<=0 = 从没拉到过 → false）。 */
    fun isFresh(fetchedAtMs: Long, now: Long, ttlMs: Long = MEMBERSHIP_TTL_MS): Boolean {
        if (fetchedAtMs <= 0L) return false
        val age = now - fetchedAtMs
        return age >= 0L && age < ttlMs
    }

    /**
     * 服务端下发的权益快照 TTL（秒）→ 本地新鲜期（毫秒）。
     *
     * 2026-10-31 审计：旧算式 `ttl*1000 - 30_000` 在服务端 ttl≤30s 时会算出 0，
     * isFresh 永远 false → 专家档/子代理永久被锁（付费用户直接变砖）。
     * 现在按 ttl 的 1/6 留余量，且至少保留 5 秒新鲜期。
     */
    fun effectiveSnapshotTtlMs(ttlSeconds: Int): Long {
        val ttl = ttlSeconds.coerceIn(30, 900) * 1000L
        return (ttl - minOf(30_000L, ttl / 6L)).coerceAtLeast(5_000L)
    }

    /**
     * 解析服务端下发的到期时间（ISO 8601）。
     *
     * 兼容 PocketBase 的 `2026-10-28 12:00:00.000Z`（空格分隔）与标准 `2026-10-28T12:00:00Z`；
     * 解析不了返回 null（调用方按"不可用"处理，宁可拒绝也不误放行）。
     */
    fun parseExpiryMs(raw: String?): Long? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        // 标准 ISO（带 T）：Instant / OffsetDateTime 都能吃
        runCatching { return Instant.parse(text).toEpochMilli() }
        runCatching { return OffsetDateTime.parse(text).toInstant().toEpochMilli() }
        // PocketBase 风格 "yyyy-MM-dd HH:mm:ss.SSSZ"：把空格换成 T 再按 Instant 解析
        runCatching { return Instant.parse(text.replace(' ', 'T')).toEpochMilli() }
        // 最后兜底：当成不带时区的 UTC 本地时间
        runCatching {
            return LocalDateTime.parse(text.replace(' ', 'T').removeSuffix("Z"))
                .atZone(ZoneOffset.UTC).toInstant().toEpochMilli()
        }
        return null
    }

    /**
     * 会员是否"此刻真的可用"：
     * 有登录态 + 快照新鲜 + 服务端说 is_member + 到期时间在未来（解析不到到期时间 → 不可用）。
     */
    fun isUsable(
        info: KaiAccountClient.MembershipInfo?,
        hasToken: Boolean,
        fetchedAtMs: Long,
        now: Long,
    ): Boolean {
        if (!hasToken || info == null || !info.isMember) return false
        if (!isFresh(fetchedAtMs, now)) return false
        val expiresAt = parseExpiryMs(info.planExpires) ?: return false
        return expiresAt > now
    }

    /** 专家模式/自动模式：功能点放行 + 会员可用，缺一不可。 */
    fun canUseExpertMode(expertFeatureOk: Boolean, memberUsable: Boolean): Boolean =
        expertFeatureOk && memberUsable
}
