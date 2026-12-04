package com.mobileagent.data.remote

import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Claude Code 订阅账号 OAuth 的纯逻辑（2026-11-04 P2）。
 *
 * 用户拍板：账号由用户自行提供，服务商条款与封号风险由用户承担；这里只验证
 * "登录流程/解析/额度解析"这些能离线验证的部分（真实登录需要用户在手机上完成）。
 */
class ClaudeOAuthTest {

    @Test
    fun pkceChallengeIsDerivedFromVerifier() {
        val challenge = ClaudeOAuth.newChallenge()
        assertEquals(64, challenge.verifier.length)
        assertEquals(32, challenge.state.length)
        // 字符集必须是 RFC 7636 允许的 unreserved 字符
        assertTrue(challenge.verifier.all {
            it.isLetterOrDigit() || it in "-._~"
        })
        val expected = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(challenge.verifier.toByteArray(Charsets.UTF_8)),
        )
        assertEquals(expected, challenge.challenge)
        // 每次都不一样（随机性）
        assertFalse(challenge.verifier == ClaudeOAuth.newChallenge().verifier)
    }

    @Test
    fun authorizeUrlCarriesAllRequiredParams() {
        val challenge = ClaudeOAuth.CodeChallenge(verifier = "v".repeat(64), challenge = "chal", state = "st")
        val url = ClaudeOAuth.buildAuthorizeUrl(challenge)
        assertTrue(url, url.startsWith(ClaudeOAuth.AUTH_URL + "?"))
        assertTrue(url.contains("client_id=" + ClaudeOAuth.CLIENT_ID))
        assertTrue(url.contains("response_type=code"))
        assertTrue(url.contains("code_challenge=chal"))
        assertTrue(url.contains("code_challenge_method=S256"))
        assertTrue(url.contains("state=st"))
        // redirect_uri / scope 里的特殊字符必须被编码
        assertTrue(url.contains("redirect_uri=https%3A%2F%2Fplatform.claude.com%2Foauth%2Fcode%2Fcallback"))
        assertTrue(url.contains("scope=user%3Aprofile+user%3Ainference") || url.contains("scope=user%3Aprofile%20user%3Ainference"))
    }

    @Test
    fun pastedCodeAcceptsClaudeFormats() {
        assertEquals("abc123", ClaudeOAuth.parsePastedCode("abc123#state123"))
        assertEquals("abc123", ClaudeOAuth.parsePastedCode("  abc123  "))
        assertEquals("abc123", ClaudeOAuth.parsePastedCode("""{"code":"abc123","state":"s"}"""))
        assertNull(ClaudeOAuth.parsePastedCode(null))
        assertNull(ClaudeOAuth.parsePastedCode("  "))
        // 只粘贴了 #state、没有 code → 视为空
        assertNull(ClaudeOAuth.parsePastedCode("#state123"))
        assertEquals("state123", ClaudeOAuth.parsePastedState("abc123#state123"))
        assertEquals("s", ClaudeOAuth.parsePastedState("""{"code":"abc","state":"s"}"""))
        assertNull(ClaudeOAuth.parsePastedState("abc123"))
    }

    @Test
    fun tokenResponseParsesAccessRefreshAndExpiry() {
        val now = 1_700_000_000_000L
        val body = """
            {"access_token":"sk-ant-oat01-xxx","refresh_token":"sk-ant-ort01-yyy","expires_in":3600,
             "scope":"user:profile user:inference",
             "account":{"email_address":"a@b.com","plan":"Max 20x"}}
        """.trimIndent()
        val tokens = ClaudeOAuth.parseTokenResponse(body, now)
        assertNotNull(tokens)
        assertEquals("sk-ant-oat01-xxx", tokens!!.accessToken)
        assertEquals("sk-ant-ort01-yyy", tokens.refreshToken)
        assertEquals(now + 3_600_000L, tokens.expiresAt)
        assertEquals("a@b.com", tokens.accountEmail)
        assertEquals("Max 20x", tokens.plan)
        assertFalse(tokens.isExpiring(now))
        assertTrue(tokens.isExpiring(now + 3_600_000L - 60_000L))
        // 坏 JSON / 缺 access_token → null（UI 提示登录失败，不崩）
        assertNull(ClaudeOAuth.parseTokenResponse("not json"))
        assertNull(ClaudeOAuth.parseTokenResponse("""{"refresh_token":"r"}"""))
    }

    @Test
    fun usageParsesFiveHourAndWeeklyWindows() {
        // utilization 可能是 0~1 小数，也可能是 0~100 整数，都归一成百分比
        val body = """
            {"five_hour":{"utilization":0.42,"resets_at":"2026-11-04T12:00:00Z"},
             "seven_day":{"utilization":80,"resets_at":"2026-11-07T00:00:00Z"}}
        """.trimIndent()
        val windows = ClaudeOAuth.parseUsage(body)
        assertEquals(2, windows.size)
        assertEquals("5 小时（滚动）", windows[0].label)
        assertEquals(42, windows[0].utilization)
        assertEquals(58, windows[0].remaining)
        assertEquals("2026-11-04T12:00:00Z", windows[0].resetsAt)
        assertEquals("本周", windows[1].label)
        assertEquals(80, windows[1].utilization)
        // 外面再包一层 usage 的变体也兼容
        val nested = ClaudeOAuth.parseUsage("""{"usage":{"five_hour":{"utilization":10}}}""")
        assertEquals(1, nested.size)
        assertEquals(10, nested[0].utilization)
        // 坏数据返回空列表
        assertEquals(0, ClaudeOAuth.parseUsage("oops").size)
        assertEquals(0, ClaudeOAuth.parseUsage("{}").size)
    }

    @Test
    fun identityAndBetaConstantsMatchClaudeCodeRequirements() {
        // 这两个值写错会被 Anthropic 直接 403；锁死防手滑
        assertEquals("You are Claude Code, Anthropic's official CLI for Claude.", ClaudeOAuth.IDENTITY)
        assertEquals("oauth-2025-04-20", ClaudeOAuth.BETA_HEADER)
        assertEquals("9d1c250a-e61b-44d9-88ed-5944d1962f5e", ClaudeOAuth.CLIENT_ID)
        assertEquals("https://platform.claude.com/oauth/code/callback", ClaudeOAuth.REDIRECT_URI)
    }
}
