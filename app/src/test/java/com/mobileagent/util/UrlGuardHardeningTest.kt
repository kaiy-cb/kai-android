package com.mobileagent.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-28 守卫放松回归：原来"加固"过的那些拦截（DNS 解析失败拒绝、非常规数字写法、
 * IPv4-mapped IPv6、私网/回环）现在**全部放行**，且校验不再做任何 DNS 查询（离线也秒过）。
 *
 * 保留本文件是为了让"为什么放松"在测试里有据可查：只限制非网页 scheme，其余不拦。
 */
class UrlGuardHardeningTest {

    private fun ok(url: String): Boolean =
        UrlGuard.validate(url, allowPrivate = false) is UrlGuard.Verdict.Ok

    @Test
    fun dnsFailureNoLongerBlocks() {
        // 超长标签在旧实现里必然解析失败 → 拒绝；现在不做解析，直接放行给连接阶段报真实错误
        val invalidHost = "a".repeat(64) + ".com"
        assertTrue("不再因为解析失败而拒绝", ok("https://$invalidHost/path"))
        assertTrue(ok("https://fake.invalid/x"))
        assertTrue(ok("https://mcp.context7.com/mcp"))
    }

    @Test
    fun nonCanonicalNumericHostsAreAllowed() {
        // 这些写法历史上可能指向 127.0.0.1；用户明确表示"没必要"再防
        assertTrue(ok("http://127.1/"))
        assertTrue(ok("http://2130706433/"))
        assertTrue(ok("http://0x7f000001/"))
        assertTrue(ok("http://127.000.000.001/"))
    }

    @Test
    fun ipv4MappedIpv6AndPrivateRangesAreAllowed() {
        assertTrue(ok("http://[::ffff:7f00:1]/"))
        assertTrue(ok("http://[::ffff:c0a8:101]/"))
        assertTrue(ok("https://127.0.0.1/x"))
        assertTrue(ok("https://192.168.1.1/x"))
        assertTrue(ok("http://169.254.169.254/latest/meta-data"))
    }

    @Test
    fun allowPrivateFlagNoLongerChangesAnything() {
        // 参数保留只为调用方兼容；新口径下两种取值结果一致
        assertEquals(
            UrlGuard.validate("http://192.168.1.10:11434/v1", true),
            UrlGuard.validate("http://192.168.1.10:11434/v1", false),
        )
        assertEquals(
            UrlGuard.validate("http://[::ffff:7f00:1]/", true),
            UrlGuard.validate("http://[::ffff:7f00:1]/", false),
        )
    }

    @Test
    fun onlyNonWebSchemesRemainBlocked() {
        assertTrue(UrlGuard.validate("javascript:alert(1)", false) is UrlGuard.Verdict.Rejected)
        assertTrue(UrlGuard.validate("file:///sdcard/x.html", false) is UrlGuard.Verdict.Rejected)
        assertTrue(UrlGuard.validate("intent://x", false) is UrlGuard.Verdict.Rejected)
        // data:/blob: 等不是本次要求拦的三类 → 放行（由各调用方自己决定能不能用）
        assertTrue(ok("data:text/html,<b>x</b>"))
    }
}
