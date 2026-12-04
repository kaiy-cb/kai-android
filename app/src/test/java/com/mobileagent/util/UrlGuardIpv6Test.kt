package com.mobileagent.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-28 守卫放松：IPv6/回环/私网/映射写法全部放行（用户明确要求删掉网页风控）。
 *
 * 保留本文件是为了防止有人"顺手恢复"旧的 SSRF 拦截——它已经被产品明确否决。
 */
class UrlGuardIpv6Test {

    private fun ok(url: String) = UrlGuard.validate(url, allowPrivate = false) is UrlGuard.Verdict.Ok

    @Test
    fun ipv4MappedIpv6IsAllowed() {
        assertTrue(ok("http://[::ffff:7f00:1]/"))
        assertTrue(ok("http://[0:0:0:0:0:ffff:127.0.0.1]/"))
        assertTrue(ok("http://[::ffff:127.0.0.1]/"))
        assertTrue(ok("http://[::ffff:c0a8:101]/"))
        assertTrue(ok("http://[::ffff:a9fe:a9fe]/"))
    }

    @Test
    fun plainPrivateAndLoopbackAreAllowed() {
        assertTrue(ok("http://127.0.0.1/"))
        assertTrue(ok("http://10.0.0.5/"))
        assertTrue(ok("http://192.168.1.1/"))
        assertTrue(ok("http://169.254.169.254/"))
        assertTrue(ok("http://[::1]/"))
        assertTrue(ok("http://localhost/"))
    }

    @Test
    fun publicAddressesAreStillAllowed() {
        assertTrue(ok("https://example.com/"))
        assertTrue(ok("https://1.1.1.1/"))
        assertTrue(ok("https://8.8.8.8/"))
        assertTrue(ok("http://[2606:4700:4700::1111]/"))
    }

    @Test
    fun nonWebSchemesRemainBlocked() {
        assertFalse(ok("file:///etc/passwd"))
        assertFalse(ok("javascript:alert(1)"))
        // ftp 不属于"必须拦的三类"，放行（由调用方决定能否使用）
        assertTrue(ok("ftp://example.com/"))
    }

    @Test
    fun loopbackHelperCoversIpv6AndPrivateRanges() {
        assertTrue(UrlGuard.isLoopbackHost("::1"))
        assertTrue(UrlGuard.isLoopbackHost("fc00::1"))
        assertTrue(UrlGuard.isLoopbackHost("fe80::1"))
        assertTrue(UrlGuard.isLoopbackHost("10.1.2.3"))
        assertFalse(UrlGuard.isLoopbackHost("2606:4700::1111"))
        assertFalse(UrlGuard.isLoopbackHost("1.1.1.1"))
    }
}
