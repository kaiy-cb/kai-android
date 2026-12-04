package com.mobileagent.security

/**
 * H10（2026-11-01 会员防护改造）：短期权益 token 缓存。
 *
 * 服务端 `/api/kai/ent/token` 签发 10 分钟 token（服务端 HMAC，客户端不可伪造），
 * 客户端每次 /api/kai/ 请求带 `X-KAI-Ent-Token`；服务端在配置强制后校验。
 *
 * 安全边界：这个 token **只用于携带/展示**，不参与客户端放行判定——真正的权限仍在
 * 服务端（DB 权益 + requireFeature gate）。这样即使 patch 客户端，也拿不到服务端签发的
 * token 去调用能力接口。
 */
object EntitlementTokenStore {

    @Volatile private var tokenValue: String? = null
    @Volatile private var expEpochSec: Long = 0L

    /** 当前可用 token（过期返回 null）。 */
    fun token(): String? {
        val t = tokenValue ?: return null
        if (expEpochSec > 0 && System.currentTimeMillis() / 1000 >= expEpochSec - 30) return null
        return t.takeIf { it.isNotBlank() }
    }

    /** 是否需要刷新（无 token 或剩余 < 60 秒）。 */
    fun needsRefresh(): Boolean {
        val t = tokenValue ?: return true
        if (t.isBlank()) return true
        return expEpochSec <= 0 || System.currentTimeMillis() / 1000 >= expEpochSec - 60
    }

    fun update(token: String, expEpochSec: Long) {
        tokenValue = token.takeIf { it.isNotBlank() }
        this.expEpochSec = expEpochSec
    }

    fun clear() {
        tokenValue = null
        expEpochSec = 0L
    }
}
