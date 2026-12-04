package com.mobileagent.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内置浏览器 URL 补全（2026-10-28 真机反馈：本地预览页打不开 / 一律补 https）。
 *
 * 规则：无协议时按 host 判断——本机/内网补 http，其它域名补 https；
 * javascript:/file:/intent: 返回 null（调用方给"不是网页地址"提示）。
 */
class BrowserUrlTest {

    @Test
    fun `localhost and loopback complete to http`() {
        assertEquals("http://localhost:3000", BrowserUrl.complete("localhost:3000"))
        assertEquals("http://127.0.0.1:8080/game", BrowserUrl.complete("127.0.0.1:8080/game"))
        assertEquals("http://[::1]:8080/", BrowserUrl.complete("[::1]:8080/"))
        assertEquals("http://0.0.0.0:9000", BrowserUrl.complete("0.0.0.0:9000"))
    }

    @Test
    fun `private ranges complete to http`() {
        assertEquals("http://10.0.0.5:8000", BrowserUrl.complete("10.0.0.5:8000"))
        assertEquals("http://172.16.3.4:8080/x", BrowserUrl.complete("172.16.3.4:8080/x"))
        assertEquals("http://192.168.1.10:3000", BrowserUrl.complete("192.168.1.10:3000"))
        assertEquals("http://169.254.1.1/", BrowserUrl.complete("169.254.1.1/"))
        // Clash/Surge fake-IP 段也按本地处理（国内代理常见）
        assertEquals("http://198.18.0.37:8080", BrowserUrl.complete("198.18.0.37:8080"))
        assertEquals("http://198.19.1.1", BrowserUrl.complete("198.19.1.1"))
    }

    @Test
    fun `lan hostnames complete to http`() {
        assertEquals("http://mypc.local:8080", BrowserUrl.complete("mypc.local:8080"))
        assertEquals("http://router.lan", BrowserUrl.complete("router.lan"))
        assertEquals("http://box.internal/mcp", BrowserUrl.complete("box.internal/mcp"))
    }

    @Test
    fun `public domains complete to https`() {
        assertEquals("https://api.example.com", BrowserUrl.complete("api.example.com"))
        assertEquals("https://example.com/path?q=1", BrowserUrl.complete("example.com/path?q=1"))
        // 172.32 不在私网段 → 按公网补 https
        assertEquals("https://172.32.0.1:8080", BrowserUrl.complete("172.32.0.1:8080"))
    }

    @Test
    fun `existing http and https are returned unchanged`() {
        assertEquals("https://example.com/a", BrowserUrl.complete("https://example.com/a"))
        assertEquals("http://127.0.0.1:8765/a.html", BrowserUrl.complete("http://127.0.0.1:8765/a.html"))
    }

    @Test
    fun `non web schemes are rejected except local file`() {
        assertNull(BrowserUrl.complete("javascript:alert(1)"))
        assertNull(BrowserUrl.complete("intent://scan/#Intent;end"))
        assertNull(BrowserUrl.complete("mailto:a@b.com"))
        // 2026-10-28 真机 A/B：内置浏览器要能渲染本地 HTML（agent 生成的页面预览/截图）
        assertEquals("file:///sdcard/index.html", BrowserUrl.complete("file:///sdcard/index.html"))
    }

    @Test
    fun `empty input is rejected`() {
        assertNull(BrowserUrl.complete(""))
        assertNull(BrowserUrl.complete("   "))
    }

    @Test
    fun `host parsing strips port user info and brackets`() {
        assertEquals("localhost", BrowserUrl.hostOf("localhost:3000/a"))
        assertEquals("127.0.0.1", BrowserUrl.hostOf("127.0.0.1:8080"))
        assertEquals("example.com", BrowserUrl.hostOf("example.com?q=1"))
        assertEquals("example.com", BrowserUrl.hostOf("user:pass@example.com/x"))
        assertEquals("::1", BrowserUrl.hostOf("[::1]:8080"))
        assertTrue(BrowserUrl.isLocalHost("localhost"))
        assertFalse(BrowserUrl.isLocalHost("example.com"))
    }
}
