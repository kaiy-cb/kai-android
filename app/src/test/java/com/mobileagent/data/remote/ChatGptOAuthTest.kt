package com.mobileagent.data.remote

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ChatGPT / Codex 订阅账号（设备码登录）的纯逻辑（2026-11-04 P2）。
 *
 * 用户拍板：账号与订阅由用户自行提供，服务端条款/封号风险由用户承担；这里只验证能离线验证的
 * 设备码/令牌/JWT claims/额度解析（真实登录需要用户去网页确认）。
 */
class ChatGptOAuthTest {

    private fun b64Url(text: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

    private fun jwt(payloadJson: String): String = b64Url("""{"alg":"none"}""") + "." + b64Url(payloadJson) + ".sig"

    @Test
    fun deviceCodeParsesFieldsAndDefaults() {
        val body = """
            {"device_code":"dc-123","user_code":"ABCD-EFGH",
             "verification_uri":"https://auth.openai.com/codex/device",
             "verification_uri_complete":"https://auth.openai.com/codex/device?user_code=ABCD-EFGH",
             "interval":5,"expires_in":900}
        """.trimIndent()
        val device = ChatGptOAuth.parseDeviceCode(body)
        assertNotNull(device)
        assertEquals("dc-123", device!!.deviceCode)
        assertEquals("ABCD-EFGH", device.userCode)
        assertEquals("https://auth.openai.com/codex/device", device.verificationUri)
        assertTrue(device.verificationUriComplete.contains("ABCD-EFGH"))
        assertEquals(5, device.intervalSeconds)
        assertEquals(900, device.expiresInSeconds)
        // 缺字段 → null（UI 提示登录码获取失败，不崩）
        assertNull(ChatGptOAuth.parseDeviceCode("{}"))
        assertNull(ChatGptOAuth.parseDeviceCode("not json"))
    }

    @Test
    fun tokenResponseExtractsAccountIdPlanAndEmailFromJwt() {
        val now = 1_700_000_000_000L
        val access = jwt(
            """{"https://api.openai.com/auth":{"chatgpt_account_id":"acc-1","chatgpt_plan_type":"plus"}}""",
        )
        val idToken = jwt("""{"email":"user@example.com"}""")
        val body = """{"access_token":"$access","refresh_token":"ref-1","id_token":"$idToken","expires_in":3600}"""
        val tokens = ChatGptOAuth.parseTokenResponse(body, now)
        assertNotNull(tokens)
        assertEquals("acc-1", tokens!!.accountId)
        assertEquals("plus", tokens.planType)
        assertEquals("user@example.com", tokens.email)
        assertEquals("ref-1", tokens.refreshToken)
        assertEquals(now + 3_600_000L, tokens.expiresAt)
        assertFalse(tokens.isExpiring(now))
        assertTrue(tokens.isExpiring(now + 3_600_000L - 60_000L))
        assertNull(ChatGptOAuth.parseTokenResponse("""{"refresh_token":"only"}"""))
        assertNull(ChatGptOAuth.parseTokenResponse("junk"))
    }

    @Test
    fun jwtClaimsHandlesInvalidTokens() {
        assertNull(ChatGptOAuth.jwtClaims("not-a-jwt"))
        assertNull(ChatGptOAuth.jwtClaims("a.b.c"))
        val claims = ChatGptOAuth.jwtClaims(jwt("""{"email":"x@y.z"}"""))
        assertEquals("x@y.z", claims!!["email"].toString().trim('"'))
    }

    @Test
    fun usageParsesPrimaryAndSecondaryWindows() {
        val body = """
            {"plan_type":"plus","rate_limit":{
              "primary_window":{"used_percent":12.5,"limit_window_seconds":18000,"reset_at":1762345678},
              "secondary_window":{"used_percent":40,"limit_window_seconds":604800}
            }}
        """.trimIndent()
        val windows = ChatGptOAuth.parseUsage(body)
        assertEquals(2, windows.size)
        assertEquals("5 小时（滚动）", windows[0].label)
        assertEquals(12, windows[0].utilization)
        assertEquals(88, windows[0].remaining)
        assertEquals("本周", windows[1].label)
        assertEquals(40, windows[1].utilization)
        // 没有窗口秒数时按顺序命名
        val unnamed = ChatGptOAuth.parseUsage("""{"primary":{"used_percent":10},"secondary":{"used_percent":20}}""")
        assertEquals(2, unnamed.size)
        assertEquals("5 小时（滚动）", unnamed[0].label)
        assertEquals("本周", unnamed[1].label)
        // 坏数据 → 空列表
        assertEquals(0, ChatGptOAuth.parseUsage("junk").size)
        assertEquals(0, ChatGptOAuth.parseUsage("{}").size)
    }

    @Test
    fun constantsMatchCodexClientContract() {
        assertEquals("app_EMoamEEZ73f0CkXaXp7hrann", ChatGptOAuth.CLIENT_ID)
        assertEquals("https://auth.openai.com/oauth/device/code", ChatGptOAuth.DEVICE_CODE_URL)
        assertEquals("https://auth.openai.com/oauth/token", ChatGptOAuth.TOKEN_URL)
        assertEquals("codex_cli_rs", ChatGptOAuth.ORIGINATOR)
        assertEquals("responses=experimental", ChatGptOAuth.BETA_HEADER)
        assertEquals("https://chatgpt.com/backend-api/wham/usage", ChatGptOAuth.USAGE_URL)
    }

    @Test
    fun regionBlockErrorsAreTranslatedToActionableText() {
        // 中国大陆网络访问 auth.openai.com 会直接 403 unsupported_country_region_territory，
        // 必须告诉用户"是网络/地区问题"，而不是甩一个 HTTP 403（真机实测）。
        val body = """{"error":{"code":"unsupported_country_region_territory","message":"Country, region, or territory not supported","type":"request_forbidden"}}"""
        val text = ChatGptOAuthClient().apiErrorMessage(403, body)
        assertTrue(text, text.contains("网络/地区"))
        assertTrue(text, text.contains("代理") || text.contains("海外"))
        // 其它未知错误至少带上错误码，便于排查
        val unknown = ChatGptOAuthClient().apiErrorMessage(400, """{"error":{"code":"invalid_request","message":"bad"}}""")
        assertTrue(unknown.contains("invalid_request"))
        assertTrue(ChatGptOAuthClient().apiErrorMessage(429, "").contains("频繁"))
    }
}
