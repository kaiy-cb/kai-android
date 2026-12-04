package com.mobileagent.data.remote

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * GitHub Copilot 订阅账号（2026-11-04 P2，账号型适配器）。
 *
 * ⚠️ 风险边界（用户 2026-11-04 拍板）：账号与订阅由用户自行提供，服务商条款与封号风险由用户承担；
 * KAI 只负责把登录流程做出来，不做账号池/共享转售。
 *
 * 技术事实（2026-11 调研）：
 * - GitHub OAuth **设备码流程**（Copilot 客户端公开 client_id `Iv1.b507a08c87ecfe98`）：
 *   `POST github.com/login/device/code` → 用户去网页输 code → 轮询 `github.com/login/oauth/access_token`；
 * - 用 GitHub token 换短期 Copilot token：`POST api.github.com/copilot_internal/v2/token`，
 *   要带 `Copilot-Integration-Id: vscode-chat` 与 `Editor-Version`；
 * - 聊天是对 `https://api.githubcopilot.com` 的 OpenAI 兼容接口，同样要带
 *   `Copilot-Integration-Id` / `Editor-Version` 头；
 * - 额度：`GET api.github.com/copilot_internal/user` → `quota_snapshots`（高级请求 / 聊天），
 *   每桶给 `percent_remaining`（剩余百分比，UI 换算成已用）。
 */
object GitHubCopilotOAuth {

    const val CLIENT_ID = "Iv1.b507a08c87ecfe98"
    const val SCOPE = "read:user"
    const val DEVICE_CODE_URL = "https://github.com/login/device/code"
    const val ACCESS_TOKEN_URL = "https://github.com/login/oauth/access_token"
    const val COPILOT_TOKEN_URL = "https://api.github.com/copilot_internal/v2/token"
    const val USAGE_URL = "https://api.github.com/copilot_internal/user"
    const val CHAT_BASE_URL = "https://api.githubcopilot.com"
    const val INTEGRATION_ID = "vscode-chat"
    const val EDITOR_VERSION = "KAI/0.1.146"
    const val REFRESH_SKEW_MS = 5 * 60 * 1000L

    data class DeviceCode(
        val deviceCode: String,
        val userCode: String,
        val verificationUri: String,
        val intervalSeconds: Int,
        val expiresInSeconds: Int,
    )

    data class CopilotAccount(
        /** 短期 Copilot token（用于 api.githubcopilot.com / 用量接口）。 */
        val copilotToken: String,
        /** GitHub OAuth token（用来续期 Copilot token；也可查额度）。 */
        val githubToken: String,
        val expiresAt: Long,
        val login: String = "",
        val plan: String = "",
    ) {
        fun isExpiring(now: Long = System.currentTimeMillis()): Boolean =
            expiresAt > 0 && expiresAt - REFRESH_SKEW_MS <= now
    }

    data class UsageWindow(val label: String, val utilization: Int, val resetsAt: String = "") {
        val remaining: Int get() = (100 - utilization).coerceIn(0, 100)
    }

    fun parseDeviceCode(body: String): DeviceCode? {
        val obj = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val deviceCode = obj["device_code"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val userCode = obj["user_code"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
        val verificationUri = obj["verification_uri"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: "https://github.com/login/device"
        val interval = obj["interval"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 5
        val expires = obj["expires_in"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 900
        return DeviceCode(
            deviceCode = deviceCode,
            userCode = userCode,
            verificationUri = verificationUri,
            intervalSeconds = interval.coerceIn(1, 60),
            expiresInSeconds = expires.coerceIn(60, 1800),
        )
    }

    /** GitHub access_token 响应（成功 `access_token`；失败 `error` + `error_description`）。 */
    fun parseAccessToken(body: String): String? {
        val obj = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        return obj["access_token"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
    }

    /** 轮询响应里的错误码（authorization_pending / slow_down / expired_token / access_denied）。 */
    fun parseErrorCode(body: String): String? {
        val obj = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        return obj["error"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    }

    /** 解析 Copilot token 响应：`{"token":"...","expires_at":1762...}`。 */
    fun parseCopilotToken(body: String, now: Long = System.currentTimeMillis()): Pair<String, Long>? {
        val obj = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val token = obj["token"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val expiresAt = obj["expires_at"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            ?.let { if (it > 10_000_000_000L) it else it * 1000L }
            ?: (now + 25 * 60 * 1000L)
        return token to expiresAt
    }

    /** 解析 GitHub 用户信息（登录名 / 套餐字段可能不存在）。 */
    fun parseUser(body: String): Pair<String, String> {
        val obj = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return "" to ""
        val login = obj["login"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val plan = obj["copilot_plan"]?.jsonPrimitive?.contentOrNull
            ?: obj["plan"]?.jsonPrimitive?.contentOrNull.orEmpty()
        return login to plan
    }

    /**
     * 解析 Copilot 额度（未公开接口）：
     * `{"quota_snapshots":{"premium_interactions":{"percent_remaining":80,...},"chat":{...}}}`。
     * 兼容 snake/camel；percent_remaining → 已用 = 100 - remaining。
     */
    fun parseUsage(body: String): List<UsageWindow> {
        val root = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
        val snapshots = (root["quota_snapshots"] ?: root["quotaSnapshots"]) as? JsonObject
            ?: return emptyList()
        val resetDate = root["quota_reset_date"]?.jsonPrimitive?.contentOrNull
            ?: root["quotaResetDate"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val specs = listOf(
            "premium_interactions" to "高级请求（本月）",
            "premiumInteractions" to "高级请求（本月）",
            "chat" to "聊天额度",
        )
        val out = ArrayList<UsageWindow>()
        for ((key, label) in specs) {
            val bucket = snapshots[key] as? JsonObject ?: continue
            val remaining = bucket["percent_remaining"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                ?: bucket["percentRemaining"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                ?: continue
            val reset = bucket["quota_reset_date"]?.jsonPrimitive?.contentOrNull
                ?: bucket["quotaResetDate"]?.jsonPrimitive?.contentOrNull
                ?: resetDate
            out += UsageWindow(
                label = label,
                utilization = (100 - remaining).toInt().coerceIn(0, 100),
                resetsAt = reset,
            )
        }
        return out.distinctBy { it.label }
    }
}
