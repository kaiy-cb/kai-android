package com.mobileagent.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GitHub Copilot 订阅账号（设备码登录）的纯逻辑（2026-11-04 P2）。
 * 用户拍板：账号由用户提供，条款/封号风险自担；这里只验证可离线验证的解析与额度映射。
 */
class GitHubCopilotOAuthTest {

    @Test
    fun deviceCodeParsesGitHubFields() {
        val body = """
            {"device_code":"dc-1","user_code":"ABCD-1234",
             "verification_uri":"https://github.com/login/device",
             "expires_in":900,"interval":5}
        """.trimIndent()
        val device = GitHubCopilotOAuth.parseDeviceCode(body)
        assertNotNull(device)
        assertEquals("dc-1", device!!.deviceCode)
        assertEquals("ABCD-1234", device.userCode)
        assertEquals("https://github.com/login/device", device.verificationUri)
        assertEquals(5, device.intervalSeconds)
        assertEquals(900, device.expiresInSeconds)
        assertNull(GitHubCopilotOAuth.parseDeviceCode("{}"))
        assertNull(GitHubCopilotOAuth.parseDeviceCode("junk"))
    }

    @Test
    fun accessTokenAndPollingErrorsAreParsed() {
        assertEquals("gho_abc", GitHubCopilotOAuth.parseAccessToken("""{"access_token":"gho_abc","token_type":"bearer"}"""))
        assertNull(GitHubCopilotOAuth.parseAccessToken("""{"error":"authorization_pending"}"""))
        assertEquals("authorization_pending", GitHubCopilotOAuth.parseErrorCode("""{"error":"authorization_pending"}"""))
        assertEquals("slow_down", GitHubCopilotOAuth.parseErrorCode("""{"error":"slow_down"}"""))
        assertNull(GitHubCopilotOAuth.parseErrorCode("""{"access_token":"x"}"""))
    }

    @Test
    fun copilotTokenExpiryParsedFromSecondsOrMillis() {
        val now = 1_700_000_000_000L
        val sec = GitHubCopilotOAuth.parseCopilotToken("""{"token":"cop-1","expires_at":1762345678}""", now)
        assertEquals("cop-1", sec!!.first)
        assertEquals(1_762_345_678_000L, sec.second)
        val millis = GitHubCopilotOAuth.parseCopilotToken("""{"token":"cop-2","expires_at":1762345678000}""", now)
        assertEquals(1_762_345_678_000L, millis!!.second)
        // 缺 expires_at：保守按 25 分钟
        val fallback = GitHubCopilotOAuth.parseCopilotToken("""{"token":"cop-3"}""", now)
        assertEquals(now + 25 * 60 * 1000L, fallback!!.second)
        assertNull(GitHubCopilotOAuth.parseCopilotToken("""{"expires_at":123}"""))
        assertTrue(
            GitHubCopilotOAuth.CopilotAccount(
                copilotToken = "c",
                githubToken = "g",
                expiresAt = now + 60_000L,
            ).isExpiring(now),
        )
    }

    @Test
    fun userInfoParsesLoginAndPlan() {
        val (login, plan) = GitHubCopilotOAuth.parseUser("""{"login":"octocat","copilot_plan":"individual"}""")
        assertEquals("octocat", login)
        assertEquals("individual", plan)
        assertEquals("" to "", GitHubCopilotOAuth.parseUser("junk"))
    }

    @Test
    fun usageMapsPercentRemainingToUsed() {
        // 官方 internal 接口：percent_remaining → UI 的"已用"
        val body = """
            {"quota_snapshots":{
              "premium_interactions":{"percent_remaining":80,"quota_reset_date":"2026-12-01"},
              "chat":{"percent_remaining":95}
            }}
        """.trimIndent()
        val windows = GitHubCopilotOAuth.parseUsage(body)
        assertEquals(2, windows.size)
        assertEquals("高级请求（本月）", windows[0].label)
        assertEquals(20, windows[0].utilization)
        assertEquals(80, windows[0].remaining)
        assertEquals("2026-12-01", windows[0].resetsAt)
        assertEquals("聊天额度", windows[1].label)
        assertEquals(5, windows[1].utilization)
        // camelCase 变体也兼容
        val camel = GitHubCopilotOAuth.parseUsage(
            """{"quotaSnapshots":{"premiumInteractions":{"percentRemaining":50},"chat":{"percentRemaining":100}}}""",
        )
        assertEquals(2, camel.size)
        assertEquals(50, camel[0].utilization)
        assertEquals(0, camel[1].utilization)
        // 坏数据 → 空
        assertEquals(0, GitHubCopilotOAuth.parseUsage("junk").size)
        assertEquals(0, GitHubCopilotOAuth.parseUsage("{}").size)
    }

    @Test
    fun constantsMatchCopilotClientContract() {
        assertEquals("Iv1.b507a08c87ecfe98", GitHubCopilotOAuth.CLIENT_ID)
        assertEquals("https://github.com/login/device/code", GitHubCopilotOAuth.DEVICE_CODE_URL)
        assertEquals("https://api.github.com/copilot_internal/v2/token", GitHubCopilotOAuth.COPILOT_TOKEN_URL)
        assertEquals("https://api.githubcopilot.com", GitHubCopilotOAuth.CHAT_BASE_URL)
        assertEquals("vscode-chat", GitHubCopilotOAuth.INTEGRATION_ID)
    }
}
