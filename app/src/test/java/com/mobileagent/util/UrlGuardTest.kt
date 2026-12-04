package com.mobileagent.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-28 用户要求"网页风控删掉、放松到几乎不拦"：
 * 守卫只做两条最基本的事 —— 地址非空 + 拒绝 javascript:/file:///intent:// 这类非网页 scheme。
 * 原来那套私网/回环/保留地址/DNS 解析/明文 HTTP 的拦截全部删除（真机实测把本地预览页、
 * 卡网域名、http 中转站都拦了）。
 */
class UrlGuardTest {

    private fun rejected(url: String): UrlGuard.Verdict.Rejected? =
        UrlGuard.validate(url, allowPrivate = false) as? UrlGuard.Verdict.Rejected

    @Test
    fun `only non web schemes are rejected`() {
        assertTrue(rejected("javascript:alert(1)") != null)
        assertTrue(rejected("JavaScript:alert(1)") != null)
        assertTrue(rejected("file:///etc/passwd") != null)
        assertTrue(rejected("intent://scan/#Intent;scheme=zxing;end") != null)
    }

    @Test
    fun `rejection message is actionable and not scary`() {
        val reason = rejected("javascript:alert(1)")?.reason.orEmpty()
        assertTrue("要说清只能打开网页：" + reason, reason.contains("http"))
        assertFalse("不再出现安全恐吓文案", reason.contains("安全"))
        assertFalse(reason.contains("拦截"))
    }

    @Test
    fun `empty address is rejected`() {
        assertTrue(rejected("") != null)
        assertTrue(rejected("   ") != null)
    }

    @Test
    fun `localhost loopback and private ip are allowed`() {
        assertEquals(UrlGuard.Verdict.Ok, UrlGuard.validate("http://localhost:8080/mcp", false))
        assertEquals(UrlGuard.Verdict.Ok, UrlGuard.validate("http://127.0.0.1:8765/shooter.html", false))
        assertEquals(UrlGuard.Verdict.Ok, UrlGuard.validate("http://[::1]:8080/mcp", false))
        assertEquals(UrlGuard.Verdict.Ok, UrlGuard.validate("http://192.168.1.10:3000/mcp", false))
        assertEquals(UrlGuard.Verdict.Ok, UrlGuard.validate("http://10.0.0.5/mcp", false))
        assertEquals(UrlGuard.Verdict.Ok, UrlGuard.validate("http://172.16.3.4/mcp", false))
        assertEquals(UrlGuard.Verdict.Ok, UrlGuard.validate("http://169.254.1.1/mcp", false))
        assertEquals(UrlGuard.Verdict.Ok, UrlGuard.validate("http://100.64.0.1/mcp", false))
        assertEquals(UrlGuard.Verdict.Ok, UrlGuard.validate("http://0.0.0.0:8080/mcp", false))
    }

    @Test
    fun `proxy fake ip and arbitrary domains are allowed`() {
        assertEquals(UrlGuard.Verdict.Ok, UrlGuard.validate("https://198.18.0.37/frida.zip", false))
        assertEquals(UrlGuard.Verdict.Ok, UrlGuard.validate("http://198.19.1.1/file", false))
        assertEquals(UrlGuard.Verdict.Ok, UrlGuard.validate("https://api.example.com/api", false))
        assertEquals(UrlGuard.Verdict.Ok, UrlGuard.validate("http://mypc.local:8080/mcp", false))
        assertEquals(UrlGuard.Verdict.Ok, UrlGuard.validate("http://router.lan/mcp", false))
    }

    @Test
    fun `scheme less and weird input is no longer blocked`() {
        // 浏览器会在打开前补 http/https；守卫不再替它做主
        assertEquals(UrlGuard.Verdict.Ok, UrlGuard.validate("127.0.0.1:8080", false))
        assertEquals(UrlGuard.Verdict.Ok, UrlGuard.validate("localhost:3000", false))
        assertEquals(UrlGuard.Verdict.Ok, UrlGuard.validate("example.com", false))
    }

    @Test
    fun `public cleartext http is never rejected anymore`() {
        // 用户要求允许所有 http（自建中转站/本地服务常见 http）
        assertEquals(null, UrlGuard.rejectPublicCleartext("http://example.com/v1"))
        assertEquals(null, UrlGuard.rejectPublicCleartext("http://1.1.1.1/v1"))
        assertEquals(null, UrlGuard.rejectPublicCleartext("http://127.0.0.1:8080/v1"))
        assertEquals(null, UrlGuard.rejectPublicCleartext(""))
    }

    @Test
    fun `loopback helper still works for browser scheme completion`() {
        assertTrue(UrlGuard.isLoopbackHost("localhost"))
        assertTrue(UrlGuard.isLoopbackHost("127.0.0.1"))
        assertTrue(UrlGuard.isLoopbackHost("[::1]"))
        assertTrue(UrlGuard.isLoopbackHost("192.168.1.10"))
        assertTrue(UrlGuard.isLoopbackHost("172.16.0.1"))
        assertFalse(UrlGuard.isLoopbackHost("example.com"))
        assertFalse(UrlGuard.isLoopbackHost("172.32.0.1"))
        assertFalse(UrlGuard.isLoopbackHost("8.8.8.8"))
    }
}
