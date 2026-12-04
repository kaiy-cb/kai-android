package com.mobileagent.data.remote

import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Claude Code 订阅账号 OAuth（2026-11-04 P2）。
 *
 * ⚠️ 产品边界（用户 2026-11-04 拍板）：账号/订阅由用户自行提供，服务商条款与封号风险由用户承担；
 * KAI 只负责把官方登录流程做出来，不做账号池、不做共享/转售。
 *
 * 技术事实（2026-11 调研）：
 * - Client ID 是 Claude Code 的公开 OAuth 客户端 `9d1c250a-e61b-44d9-88ed-5944d1962f5e`；
 * - PKCE（S256）+ 手动回调：授权后网页显示 code，用户复制回 App（桌面 Claude Code 就是"粘贴 code"）；
 * - 推理请求要带 `Authorization: Bearer <token>` + `anthropic-beta: oauth-2025-04-20`，
 *   且 system 第一块必须是 Claude Code 身份句（否则 403）；
 * - 额度接口（未公开文档，社区实测）：`GET https://api.anthropic.com/api/oauth/usage`，
 *   返回 `five_hour` / `seven_day` 窗口的 utilization + resets_at。
 *
 * 这里只放**纯逻辑**（PKCE/URL/解析），网络在 [ClaudeOAuthClient]，存储在 [ClaudeAccountRepository]。
 */
object ClaudeOAuth {

    const val CLIENT_ID = "9d1c250a-e61b-44d9-88ed-5944d1962f5e"
    const val REDIRECT_URI = "https://platform.claude.com/oauth/code/callback"
    const val AUTH_URL = "https://platform.claude.com/oauth/authorize"
    const val TOKEN_URL = "https://platform.claude.com/v1/oauth/token"
    const val TOKEN_URL_LEGACY = "https://console.anthropic.com/v1/oauth/token"
    const val SCOPE = "user:profile user:inference"
    const val BETA_HEADER = "oauth-2025-04-20"
    const val IDENTITY = "You are Claude Code, Anthropic's official CLI for Claude."
    const val USAGE_URL = "https://api.anthropic.com/api/oauth/usage"

    /** 提前 5 分钟刷新，避免"刚好过期"的请求失败。 */
    const val REFRESH_SKEW_MS = 5 * 60 * 1000L

    data class CodeChallenge(val verifier: String, val challenge: String, val state: String)

    /** 生成 PKCE verifier/challenge + 防 CSRF 的 state（纯随机，可单测字符集/长度）。 */
    fun newChallenge(random: SecureRandom = SecureRandom()): CodeChallenge {
        val verifier = randomString(random, 64)
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.UTF_8))
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        return CodeChallenge(verifier = verifier, challenge = challenge, state = randomString(random, 32))
    }

    /** 拼授权 URL（打开系统浏览器让用户登录 Claude）。 */
    fun buildAuthorizeUrl(challenge: CodeChallenge, authUrl: String = AUTH_URL): String {
        val params = listOf(
            "code" to "true",
            "client_id" to CLIENT_ID,
            "response_type" to "code",
            "redirect_uri" to REDIRECT_URI,
            "scope" to SCOPE,
            "code_challenge" to challenge.challenge,
            "code_challenge_method" to "S256",
            "state" to challenge.state,
        )
        return authUrl.trimEnd('?') + "?" + params.joinToString("&") { (k, v) ->
            "$k=" + URLEncoder.encode(v, "UTF-8")
        }
    }

    /**
     * 解析用户从网页复制回来的授权码。
     * 兼容三种粘贴内容：`code#state`（Claude 回调页格式）、JSON `{"code":"..."}`、纯 code。
     */
    fun parsePastedCode(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isBlank()) return null
        val fromJson = runCatching {
            val obj = Json.parseToJsonElement(text).jsonObject
            obj["code"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()
        if (!fromJson.isNullOrBlank()) return fromJson.trim()
        return text.substringBefore('#').trim().takeIf { it.isNotBlank() }
    }

    /** 粘贴内容里的 state（`code#state` / JSON），用于与本地 state 比对；没有则 null。 */
    fun parsePastedState(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isBlank()) return null
        val fromJson = runCatching {
            val obj = Json.parseToJsonElement(text).jsonObject
            obj["state"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()
        if (!fromJson.isNullOrBlank()) return fromJson.trim()
        if (!text.contains('#')) return null
        return text.substringAfter('#').trim().takeIf { it.isNotBlank() }
    }

    // ---------- 令牌 ----------

    data class Tokens(
        val accessToken: String,
        val refreshToken: String?,
        /** 绝对时间（毫秒）；0 = 未知（按可刷新处理）。 */
        val expiresAt: Long,
        val scope: String = "",
        val accountEmail: String = "",
        val plan: String = "",
    ) {
        fun isExpiring(now: Long = System.currentTimeMillis()): Boolean =
            expiresAt > 0 && expiresAt - REFRESH_SKEW_MS <= now
    }

    /** 解析 OAuth token 响应（授权码换 token / refresh 同结构）。 */
    fun parseTokenResponse(body: String, now: Long = System.currentTimeMillis()): Tokens? {
        val obj = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val access = obj["access_token"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotBlank() } ?: return null
        val refresh = obj["refresh_token"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotBlank() }
        val expiresIn = obj["expires_in"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
            ?.toLong() ?: 3600L
        val scope = obj["scope"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val accountObj = obj["account"] as? JsonObject
        val email = accountObj?.get("email_address")?.jsonPrimitive?.contentOrNull.orEmpty()
        val plan = accountObj?.get("plan")?.jsonPrimitive?.contentOrNull
            ?: obj["subscription_type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        return Tokens(
            accessToken = access,
            refreshToken = refresh,
            expiresAt = now + expiresIn.coerceIn(60L, 7 * 24 * 3600L) * 1000L,
            scope = scope,
            accountEmail = email,
            plan = plan,
        )
    }

    // ---------- 额度 ----------

    data class UsageWindow(
        /** 5 小时滚动窗口 / 本周 */
        val label: String,
        /** 已用百分比 0..100（接口可能给 0~1 的小数，统一换算）。 */
        val utilization: Int,
        val resetsAt: String = "",
    ) {
        val remaining: Int get() = (100 - utilization).coerceIn(0, 100)
    }

    /**
     * 解析额度响应（社区实测结构，未公开文档；缺字段时返回空列表，不让 UI 崩）。
     * 兼容 `{"five_hour":{...},"seven_day":{...}}` 与外面再包一层 `usage` 的变体。
     */
    fun parseUsage(body: String): List<UsageWindow> {
        val root = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
        val source = (root["usage"] as? JsonObject) ?: root
        val specs = listOf("five_hour" to "5 小时（滚动）", "seven_day" to "本周")
        return specs.mapNotNull { (key, label) ->
            val node = source[key] as? JsonObject ?: return@mapNotNull null
            val raw = node["utilization"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                ?: return@mapNotNull null
            val percent = if (raw <= 1.0) (raw * 100).toInt() else raw.toInt()
            UsageWindow(
                label = label,
                utilization = percent.coerceIn(0, 100),
                resetsAt = node["resets_at"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            )
        }
    }

    private fun randomString(random: SecureRandom, length: Int): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
        return buildString(length) { repeat(length) { append(alphabet[random.nextInt(alphabet.length)]) } }
    }
}
