package com.mobileagent.data.remote

import java.net.URLEncoder
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gemini CLI（Google 账号订阅）的纯逻辑（2026-11-04 P2）。
 * 用户拍板：账号由用户提供、条款/封号风险自担；这里只验证可离线验证的 URL/回调/令牌/项目/额度解析。
 */
class GeminiOAuthTest {

    private fun b64Url(text: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

    private fun jwt(payloadJson: String): String = b64Url("""{"alg":"none"}""") + "." + b64Url(payloadJson) + ".sig"

    @Test
    fun authUrlCarriesPkceAndLoopbackRedirect() {
        val challenge = GeminiOAuth.CodeChallenge(verifier = "v".repeat(64), challenge = "chal", state = "st")
        val redirect = GeminiOAuth.redirectUri(12345)
        val url = GeminiOAuth.buildAuthUrl(challenge, redirect)
        assertTrue(url.startsWith(GeminiOAuth.AUTH_URL + "?"))
        assertTrue(url.contains("client_id=" + URLEncoder.encode(GeminiOAuth.CLIENT_ID, "UTF-8")))
        assertTrue(url.contains("response_type=code"))
        assertTrue(url.contains("code_challenge=chal"))
        assertTrue(url.contains("code_challenge_method=S256"))
        assertTrue(url.contains("state=st"))
        assertTrue(url.contains("access_type=offline"))
        assertTrue(url.contains("prompt=consent"))
        assertTrue(url, url.contains("redirect_uri=" + URLEncoder.encode(redirect, "UTF-8")))
        assertEquals("http://127.0.0.1:12345/oauth2callback", redirect)
    }

    @Test
    fun callbackCanBePastedAsUrlOrPlainCode() {
        val full = "http://127.0.0.1:4321/oauth2callback?state=st&code=4/0AbCdEf&scope=abc"
        val parsed = GeminiOAuth.parseCallback(full)
        assertNotNull(parsed)
        assertEquals("4/0AbCdEf", parsed!!.first)
        assertEquals("st", parsed.second)
        // 浏览器地址栏可能带尾随参数顺序变化
        val reordered = "http://127.0.0.1:9999/oauth2callback?code=xyz&state=s2"
        assertEquals("xyz", GeminiOAuth.parseCallback(reordered)!!.first)
        assertEquals("s2", GeminiOAuth.parseCallback(reordered)!!.second)
        // 直接粘 code
        assertEquals("plain-code", GeminiOAuth.parseCallback("plain-code")!!.first)
        assertNull(GeminiOAuth.parseCallback("  "))
        assertNull(GeminiOAuth.parseCallback("http://127.0.0.1:1/oauth2callback?error=access_denied"))
    }

    @Test
    fun tokenResponseExtractsEmailFromIdToken() {
        val now = 1_700_000_000_000L
        val idToken = jwt("""{"email":"user@gmail.com"}""")
        val body = """{"access_token":"ya29.abc","refresh_token":"1//ref","id_token":"$idToken","expires_in":3600}"""
        val tokens = GeminiOAuth.parseTokenResponse(body, now)
        assertNotNull(tokens)
        assertEquals("ya29.abc", tokens!!.accessToken)
        assertEquals("1//ref", tokens.refreshToken)
        assertEquals("user@gmail.com", tokens.email)
        assertEquals(now + 3_600_000L, tokens.expiresAt)
        assertFalse(tokens.isExpiring(now))
        assertTrue(tokens.isExpiring(now + 3_600_000L - 60_000L))
        assertNull(GeminiOAuth.parseTokenResponse("junk"))
        assertNull(GeminiOAuth.parseTokenResponse("""{"refresh_token":"only"}"""))
    }

    @Test
    fun projectDiscoveryAcceptsStringOrObject() {
        assertEquals("proj-1", GeminiOAuth.parseProject("""{"cloudaicompanionProject":"proj-1"}"""))
        assertEquals("proj-2", GeminiOAuth.parseProject("""{"cloudaicompanionProject":{"id":"proj-2"}}"""))
        assertEquals("", GeminiOAuth.parseProject("{}"))
        assertEquals("", GeminiOAuth.parseProject("junk"))
    }

    @Test
    fun quotaMapsLowestRemainingPerModelFamily() {
        val body = """
            {"buckets":[
              {"modelId":"gemini-2.5-pro","remainingFraction":0.9,"resetTime":"2026-11-05T00:00:00Z"},
              {"modelId":"gemini-2.5-pro-preview","remainingFraction":0.4},
              {"modelId":"gemini-2.5-flash","remainingFraction":0.75},
              {"modelId":"gemini-2.5-flash-image","remainingFraction":0.01}
            ]}
        """.trimIndent()
        val windows = GeminiOAuth.parseQuota(body)
        assertEquals(2, windows.size)
        // Pro 取最低剩余 0.4 → 已用 60%
        assertEquals("Pro 模型", windows[0].label)
        assertEquals(60, windows[0].utilization)
        assertEquals(40, windows[0].remaining)
        assertEquals("2026-11-05T00:00:00Z", windows[0].resetsAt)
        // Flash 取最低剩余 0.75 → 已用 25%（image 变体不算）
        assertEquals("Flash 模型", windows[1].label)
        assertEquals(25, windows[1].utilization)
        // 包一层 response 也兼容
        val wrapped = GeminiOAuth.parseQuota(
            """{"response":{"buckets":[{"modelId":"gemini-2.5-pro","remainingFraction":0.5}]}}""",
        )
        assertEquals(1, wrapped.size)
        assertEquals(50, wrapped[0].utilization)
        assertEquals(0, GeminiOAuth.parseQuota("junk").size)
    }

    @Test
    fun `开源版不内置第三方 OAuth 凭据`() {
        // 开源仓库默认不带任何 OAuth 客户端凭据；使用者自建 Google OAuth 客户端后填入。
        assertEquals("", GeminiOAuth.CLIENT_ID)
        assertEquals("", GeminiOAuth.CLIENT_SECRET)
        assertFalse(GeminiOAuth.isConfigured)
        assertEquals("https://oauth2.googleapis.com/token", GeminiOAuth.TOKEN_URL)
        assertEquals("https://cloudcode-pa.googleapis.com/v1internal", GeminiOAuth.CODE_ASSIST_BASE)
        assertTrue(GeminiOAuth.SCOPES.contains("cloud-platform"))
    }
}
