package com.mobileagent.data.remote

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Gemini CLI（Google 账号订阅）登录与额度（2026-11-04 P2，账号型适配器）。
 *
 * ⚠️ 风险边界（用户 2026-11-04 拍板）：账号与订阅由用户自行提供，服务商条款与封号风险由用户承担；
 * KAI 只负责把登录流程做出来，不做账号池/共享转售。
 *
 * 技术事实（2026-11 调研）：
 * - 复用 Gemini CLI 的公开 OAuth 客户端（桌面应用类型）：授权码 + PKCE + **loopback 回调**
 *   （`http://127.0.0.1:<随机端口>/oauth2callback`，桌面客户端允许任意 loopback 端口）；
 * - 推理走 Code Assist：`https://cloudcode-pa.googleapis.com/v1internal:streamGenerateContent?alt=sse`，
 *   请求体是 Gemini 原生请求**包一层** `{model, project, request}`，响应每帧再包一层 `{response:{...}}`；
 * - 项目 id：`POST v1internal:loadCodeAssist`（metadata.ideType=GEMINI_CLI）返回 `cloudaicompanionProject`；
 * - 额度：`POST v1internal:retrieveUserQuota {"project":...}` 返回各模型 `remainingFraction`。
 *
 * ## 关于 OAuth 客户端凭据（开源版默认留空）
 *
 * 原商业版内置的是 **Google 官方 Gemini CLI 的公开 OAuth 客户端**（桌面应用类型）；
 * 按 OAuth 规范，已安装应用的 client secret 本就不具备保密性，真正的凭据是用户授权后拿到的 token。
 *
 * 开源仓库**默认不内置任何第三方 OAuth 凭据**（避免公开分发第三方 client secret、
 * 也避免 GitHub secret scanning 拦截）。想用 Gemini OAuth 登录：
 * 1. 在 Google Cloud Console 创建"桌面应用"类型的 OAuth 客户端；
 * 2. 把 client_id / client_secret 填到下面两行；
 * 3. 自行确认你的使用方式符合 Google 的服务条款。
 * 留空时登录入口会明确报"未配置"；用 API Key 方式接 Gemini 不受影响。
 */
object GeminiOAuth {

    /** 留空 = 未配置（开源默认）。填自己的 Google OAuth 桌面客户端凭据后可启用登录。 */
    const val CLIENT_ID = ""
    const val CLIENT_SECRET = ""

    /** 是否已配置可用于登录的 OAuth 客户端凭据。 */
    val isConfigured: Boolean get() = CLIENT_ID.isNotBlank() && CLIENT_SECRET.isNotBlank()
    const val SCOPES =
        "https://www.googleapis.com/auth/cloud-platform " +
            "https://www.googleapis.com/auth/userinfo.email " +
            "https://www.googleapis.com/auth/userinfo.profile"
    const val AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
    const val TOKEN_URL = "https://oauth2.googleapis.com/token"
    const val CODE_ASSIST_BASE = "https://cloudcode-pa.googleapis.com/v1internal"
    const val LOAD_CODE_ASSIST_URL = "$CODE_ASSIST_BASE:loadCodeAssist"
    const val QUOTA_URL = "$CODE_ASSIST_BASE:retrieveUserQuota"
    const val REFRESH_SKEW_MS = 5 * 60 * 1000L

    data class CodeChallenge(val verifier: String, val challenge: String, val state: String)

    data class Tokens(
        val accessToken: String,
        val refreshToken: String?,
        val idToken: String?,
        val expiresAt: Long,
        val email: String = "",
        val project: String = "",
    ) {
        fun isExpiring(now: Long = System.currentTimeMillis()): Boolean =
            expiresAt > 0 && expiresAt - REFRESH_SKEW_MS <= now
    }

    data class UsageWindow(val label: String, val utilization: Int, val resetsAt: String = "") {
        val remaining: Int get() = (100 - utilization).coerceIn(0, 100)
    }

    fun newChallenge(random: SecureRandom = SecureRandom()): CodeChallenge {
        val verifier = randomString(random, 64)
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.UTF_8))
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        return CodeChallenge(verifier = verifier, challenge = challenge, state = randomString(random, 24))
    }

    fun redirectUri(port: Int): String = "http://127.0.0.1:$port/oauth2callback"

    /** 拼 Google 授权 URL（access_type=offline 才发 refresh_token）。 */
    fun buildAuthUrl(challenge: CodeChallenge, redirectUri: String): String {
        val params = listOf(
            "client_id" to CLIENT_ID,
            "redirect_uri" to redirectUri,
            "response_type" to "code",
            "scope" to SCOPES,
            "access_type" to "offline",
            "prompt" to "consent",
            "code_challenge" to challenge.challenge,
            "code_challenge_method" to "S256",
            "state" to challenge.state,
        )
        return AUTH_URL + "?" + params.joinToString("&") { (k, v) ->
            "$k=" + java.net.URLEncoder.encode(v, "UTF-8")
        }
    }

    /**
     * 从用户粘贴的"回调地址"里取 code/state（浏览器打不开 127.0.0.1 时的兜底），
     * 也接受只粘贴 code。
     */
    fun parseCallback(raw: String?): Pair<String, String?>? {
        val text = raw?.trim().orEmpty()
        if (text.isBlank()) return null
        if (text.contains("code=")) {
            val query = text.substringAfter('?', text)
            val params = query.substringBefore('#').split('&').mapNotNull { part ->
                val idx = part.indexOf('=')
                if (idx <= 0) null else part.substring(0, idx) to part.substring(idx + 1)
            }.toMap()
            val code = params["code"]?.let { java.net.URLDecoder.decode(it, "UTF-8") }
                ?.takeIf { it.isNotBlank() } ?: return null
            val state = params["state"]?.let { java.net.URLDecoder.decode(it, "UTF-8") }
            return code to state
        }
        // 看起来像回调 URL 但没有 code（用户拒绝/报错）→ 明确失败，别把整条链接当 code
        if (text.startsWith("http://", ignoreCase = true) || text.startsWith("https://", ignoreCase = true)) {
            return null
        }
        return text.takeIf { !it.contains(' ') }?.let { it to null }
    }

    fun parseTokenResponse(body: String, now: Long = System.currentTimeMillis()): Tokens? {
        val obj = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val access = obj["access_token"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotBlank() } ?: return null
        val refresh = obj["refresh_token"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val idToken = obj["id_token"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val expiresIn = obj["expires_in"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()?.toLong() ?: 3600L
        val email = idToken?.let(::jwtClaims)?.get("email")?.jsonPrimitive?.contentOrNull.orEmpty()
        return Tokens(
            accessToken = access,
            refreshToken = refresh,
            idToken = idToken,
            expiresAt = now + expiresIn.coerceIn(60L, 24 * 3600L) * 1000L,
            email = email,
            project = "",
        )
    }

    fun jwtClaims(jwt: String): JsonObject? = runCatching {
        val payload = jwt.split('.').getOrNull(1) ?: return@runCatching null
        val bytes = Base64.getUrlDecoder().decode(payload.padBase64())
        Json.parseToJsonElement(String(bytes, Charsets.UTF_8)).jsonObject
    }.getOrNull()

    /** 从 loadCodeAssist 响应里取项目 id（可能是字符串或 {id:...}）。 */
    fun parseProject(body: String): String {
        val root = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return ""
        val node = root["cloudaicompanionProject"] ?: root["response"]
        return when (node) {
            is kotlinx.serialization.json.JsonPrimitive -> node.contentOrNull.orEmpty()
            is JsonObject -> node["id"]?.jsonPrimitive?.contentOrNull
                ?: node["projectId"]?.jsonPrimitive?.contentOrNull.orEmpty()
            else -> ""
        }
    }

    /**
     * 解析 retrieveUserQuota：`{"buckets":[{"modelId":"...","remainingFraction":0.9,"resetTime":"..."}]}`
     * （也可能包一层 response）。按 Pro / Flash 两类取**最低剩余**展示。
     */
    fun parseQuota(body: String): List<UsageWindow> {
        val root = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
        val source = (root["response"] as? JsonObject) ?: root
        val buckets = (source["buckets"] as? JsonArray) ?: return emptyList()
        data class Bucket(val model: String, val remaining: Double, val reset: String)
        val parsed = buckets.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val model = obj["modelId"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val remaining = obj["remainingFraction"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                ?: return@mapNotNull null
            Bucket(model, remaining, obj["resetTime"]?.jsonPrimitive?.contentOrNull.orEmpty())
        }
        if (parsed.isEmpty()) return emptyList()
        val groups = listOf(
            "Pro 模型" to parsed.filter { it.model.contains("pro", ignoreCase = true) && !it.model.contains("image") },
            "Flash 模型" to parsed.filter { it.model.contains("flash", ignoreCase = true) && !it.model.contains("image") },
        )
        return groups.mapNotNull { (label, list) ->
            val lowest = list.minByOrNull { it.remaining } ?: return@mapNotNull null
            // 选中的模型没有 resetTime 时，用同组任意一个非空的重置时间兜底
            val reset = lowest.reset.ifBlank {
                list.firstNotNullOfOrNull { it.reset.takeIf { s -> s.isNotBlank() } }.orEmpty()
            }
            UsageWindow(
                label = label,
                utilization = ((1.0 - lowest.remaining) * 100).toInt().coerceIn(0, 100),
                resetsAt = reset,
            )
        }
    }

    private fun randomString(random: SecureRandom, length: Int): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
        return buildString(length) { repeat(length) { append(alphabet[random.nextInt(alphabet.length)]) } }
    }

    private fun String.padBase64(): String = this + "=".repeat((4 - length % 4) % 4)
}
