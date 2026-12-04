package com.mobileagent.data.remote

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * ChatGPT / Codex 订阅账号登录（2026-11-04 P2，OpenAI 账号型适配器）。
 *
 * ⚠️ 风险边界（用户 2026-11-04 拍板）：账号与订阅由用户自行提供，服务商条款与封号风险由用户承担；
 * KAI 只负责把登录流程做出来，不做账号池/共享转售。
 *
 * 技术事实（2026-11 调研）：
 * - Codex 客户端是公开 OAuth 客户端 `app_EMoamEEZ73f0CkXaXp7hrann`，支持 **设备码登录**
 *   （`POST https://auth.openai.com/oauth/device/code` → 用户去网页输 code → 轮询 token），
 *   安卓端不需要本地回调服务器；
 * - token 端点 `https://auth.openai.com/oauth/token`，刷新用 refresh_token；
 * - 推理走 ChatGPT Codex 后端 `https://chatgpt.com/backend-api/codex/responses`（Responses 协议），
 *   头要带 `Authorization: Bearer` + `chatgpt-account-id`（access token JWT 的
 *   `https://api.openai.com/auth` claim）+ `originator: codex_cli_rs` + `OpenAI-Beta: responses=experimental`。
 *
 * 纯逻辑（设备码/令牌/JWT/额度解析）在这里，网络在 [ChatGptOAuthClient]。
 */
object ChatGptOAuth {

    const val CLIENT_ID = "app_EMoamEEZ73f0CkXaXp7hrann"
    const val AUTHORIZE_URL = "https://auth.openai.com/oauth/authorize"
    const val DEVICE_CODE_URL = "https://auth.openai.com/oauth/device/code"
    const val TOKEN_URL = "https://auth.openai.com/oauth/token"
    const val SCOPE = "openid profile email offline_access"
    const val REDIRECT_URI = "http://localhost:1455/auth/callback"
    const val ORIGINATOR = "codex_cli_rs"
    const val BETA_HEADER = "responses=experimental"
    const val USAGE_URL = "https://chatgpt.com/backend-api/wham/usage"
    const val REFRESH_SKEW_MS = 5 * 60 * 1000L

    // ---------- 设备码 ----------

    data class DeviceCode(
        val deviceCode: String,
        val userCode: String,
        val verificationUri: String,
        val verificationUriComplete: String,
        val intervalSeconds: Int,
        val expiresInSeconds: Int,
    )

    fun parseDeviceCode(body: String): DeviceCode? {
        val obj = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val deviceCode = obj["device_code"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val userCode = obj["user_code"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val verificationUri = obj["verification_uri"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: "https://auth.openai.com/codex/device"
        val complete = obj["verification_uri_complete"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val interval = obj["interval"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 5
        val expires = obj["expires_in"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 900
        return DeviceCode(
            deviceCode = deviceCode,
            userCode = userCode,
            verificationUri = verificationUri,
            verificationUriComplete = complete,
            intervalSeconds = interval.coerceIn(1, 60),
            expiresInSeconds = expires.coerceIn(60, 1800),
        )
    }

    // ---------- 令牌 ----------

    data class Tokens(
        val accessToken: String,
        val refreshToken: String?,
        val idToken: String?,
        val expiresAt: Long,
        val accountId: String = "",
        val email: String = "",
        val planType: String = "",
    ) {
        fun isExpiring(now: Long = System.currentTimeMillis()): Boolean =
            expiresAt > 0 && expiresAt - REFRESH_SKEW_MS <= now
    }

    /** 解析 OAuth token 响应（设备码轮询 / refresh 同结构）。 */
    fun parseTokenResponse(body: String, now: Long = System.currentTimeMillis()): Tokens? {
        val obj = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val access = obj["access_token"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotBlank() } ?: return null
        val refresh = obj["refresh_token"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val idToken = obj["id_token"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val expiresIn = obj["expires_in"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()?.toLong() ?: 3600L
        val accessClaims = jwtClaims(access)
        val authClaims = accessClaims?.get("https://api.openai.com/auth") as? JsonObject
        val accountId = authClaims?.get("chatgpt_account_id")?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() }.orEmpty()
        val planType = authClaims?.get("chatgpt_plan_type")?.jsonPrimitive?.contentOrNull.orEmpty()
        val idClaims = idToken?.let(::jwtClaims)
        val email = idClaims?.get("email")?.jsonPrimitive?.contentOrNull.orEmpty()
        return Tokens(
            accessToken = access,
            refreshToken = refresh,
            idToken = idToken,
            expiresAt = now + expiresIn.coerceIn(60L, 24 * 3600L) * 1000L,
            accountId = accountId,
            email = email,
            planType = planType,
        )
    }

    /** 解析 JWT 的 payload（不验签：只用来读账号信息，token 本身仍由服务端校验）。 */
    fun jwtClaims(jwt: String): JsonObject? = runCatching {
        val payload = jwt.split('.').getOrNull(1) ?: return@runCatching null
        val bytes = Base64.getUrlDecoder().decode(payload.padBase64())
        Json.parseToJsonElement(String(bytes, Charsets.UTF_8)).jsonObject
    }.getOrNull()

    // ---------- 额度 ----------

    data class UsageWindow(val label: String, val utilization: Int, val resetsAt: String = "") {
        val remaining: Int get() = (100 - utilization).coerceIn(0, 100)
    }

    /**
     * 解析 ChatGPT 用量接口（未公开接口；Codex 客户端同款）。
     * 结构可能是 `rate_limit.primary_window/secondary_window` 或 `primary/secondary`，
     * 容错：递归找带 "used_percent" 的对象，按窗口秒数映射到 5 小时 / 本周。
     */
    fun parseUsage(body: String): List<UsageWindow> {
        val root = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
        val found = ArrayList<JsonObject>()
        collectUsageObjects(root, found, depth = 0)
        val windows = found.mapNotNull { obj ->
            val used = obj["used_percent"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                ?: obj["usedPercent"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                ?: return@mapNotNull null
            val seconds = obj["limit_window_seconds"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                ?: obj["window_minutes"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()?.times(60)
            val label = when {
                seconds == null -> ""
                seconds <= 6 * 3600L -> "5 小时（滚动）"
                seconds <= 8 * 86400L -> "本周"
                else -> "${(seconds / 86400L).coerceAtLeast(1)} 天"
            }
            val reset = obj["reset_at"]?.jsonPrimitive?.contentOrNull
                ?: obj["resets_at"]?.jsonPrimitive?.contentOrNull
                ?: obj["reset_after_seconds"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                    ?.let { String.format("%d 分钟后重置", it / 60) }
                ?: ""
            UsageWindow(label = label, utilization = used.toInt().coerceIn(0, 100), resetsAt = reset)
        }.distinctBy { it.label to it.utilization }
        // 没有窗口秒数时按出现顺序命名（primary → 5 小时，secondary → 本周）
        return windows.mapIndexed { index, w ->
            if (w.label.isNotBlank()) w
            else w.copy(label = if (index == 0) "5 小时（滚动）" else "本周")
        }
    }

    private fun collectUsageObjects(obj: JsonObject, out: MutableList<JsonObject>, depth: Int) {
        if (depth > 4) return
        if (obj.containsKey("used_percent") || obj.containsKey("usedPercent")) out += obj
        obj.values.forEach { value ->
            if (value is JsonObject) collectUsageObjects(value, out, depth + 1)
        }
    }

    private fun randomString(random: SecureRandom, length: Int): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
        return buildString(length) { repeat(length) { append(alphabet[random.nextInt(alphabet.length)]) } }
    }

    /** 浏览器回调流程可复用（当前默认设备码；保留给以后做 PKCE 直跳）。 */
    data class CodeChallenge(val verifier: String, val challenge: String, val state: String)

    fun newChallenge(random: SecureRandom = SecureRandom()): CodeChallenge {
        val verifier = randomString(random, 64)
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.UTF_8))
        return CodeChallenge(
            verifier = verifier,
            challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(digest),
            state = randomString(random, 32),
        )
    }

    private fun String.padBase64(): String {
        val pad = (4 - length % 4) % 4
        return this + "=".repeat(pad)
    }
}
