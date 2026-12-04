package com.mobileagent.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 应用内更新的纯逻辑：
 * - 安装包地址**同源校验**（这是"下载并安装可执行文件"的信任边界：只认官方后端）；
 * - 展示名兜底；sha256 判定（服务器没记录时放行、有记录必须一致）。
 */
class ReleaseUpdateRulesTest {

    private val base = "https://api.example.com"

    // ---------- 地址同源校验 ----------

    @Test
    fun relativePathIsJoinedWithBase() {
        assertEquals(
            "https://api.example.com/api/files/abc/def/kai.apk",
            ReleaseUpdateRules.resolveApkUrl("/api/files/abc/def/kai.apk", base),
        )
        // base 带不带尾斜杠都行
        assertEquals(
            "https://api.example.com/api/files/x",
            ReleaseUpdateRules.resolveApkUrl("/api/files/x", "https://api.example.com/"),
        )
    }

    @Test
    fun sameHostHttpsAccepted() {
        assertEquals(
            "https://api.example.com/files/kai-2.apk",
            ReleaseUpdateRules.resolveApkUrl("https://api.example.com/files/kai-2.apk", base),
        )
        // host 大小写不敏感
        assertEquals(
            // HttpUrl 会把 host 规范化为小写
            "https://api.example.com/files/x",
            ReleaseUpdateRules.resolveApkUrl("https://API.EXAMPLE.COM/files/x", base),
        )
    }

    @Test
    fun sameHostHttpIsUpgradedToHttps() {
        // 反代偶尔不回传 X-Forwarded-Proto → 服务器给出 http 地址；同源则升级为 https
        assertEquals(
            "https://api.example.com/api/files/x",
            ReleaseUpdateRules.resolveApkUrl("http://api.example.com/api/files/x", base),
        )
        assertNull("别的域名的 http 仍然拒绝",
            ReleaseUpdateRules.resolveApkUrl("http://evil.example.com/x.apk", base))
    }

    @Test
    fun userinfoBypassIsRejected() {
        // 字符串前缀是 api.example.com，但真实 host 是 evil.com（OkHttp 的 authority 规则）
        assertNull(
            "userinfo 绕过必须拒绝",
            ReleaseUpdateRules.resolveApkUrl("https://api.example.com:443@evil.com/x.apk", base),
        )
        assertNull(
            "userinfo 绕过必须拒绝",
            ReleaseUpdateRules.resolveApkUrl("https://api.example.com@evil.com/x.apk", base),
        )
        assertNull(
            "http + userinfo 同样拒绝",
            ReleaseUpdateRules.resolveApkUrl("http://api.example.com@evil.com/x.apk", base),
        )
    }

    @Test
    fun otherHostsAndSchemesRejected() {
        assertNull("别的域名拒绝（防指向任意下载源）",
            ReleaseUpdateRules.resolveApkUrl("https://evil.example.com/kai.apk", base))
        assertNull("空串拒绝", ReleaseUpdateRules.resolveApkUrl("", base))
        assertNull("空白拒绝", ReleaseUpdateRules.resolveApkUrl("   ", base))
        assertNull("同域但子域不通配",
            ReleaseUpdateRules.resolveApkUrl("https://cdn.api.example.com/kai.apk", base))
        assertNull("file 协议拒绝",
            ReleaseUpdateRules.resolveApkUrl("file:///sdcard/x.apk", base))
    }

    // ---------- 展示名 ----------

    @Test
    fun displayNameFallsBackToCode() {
        assertEquals("0.1.1", ReleaseUpdateRules.displayName("0.1.1", 2))
        assertEquals("版本 2", ReleaseUpdateRules.displayName("", 2))
        assertEquals("版本 7", ReleaseUpdateRules.displayName("   ", 7))
    }

    // ---------- sha256 ----------

    @Test
    fun sha256Rule() {
        val good = "ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789"
        assertTrue("一致（大小写不敏感）", ReleaseUpdateRules.verifySha256(good, good.lowercase()))
        assertFalse("不一致必须拒绝", ReleaseUpdateRules.verifySha256(good, "f".repeat(64)))
        assertFalse("空值必须拒绝（没有校验值就不更新）", ReleaseUpdateRules.verifySha256("", good.lowercase()))
        assertFalse("长度不对必须拒绝", ReleaseUpdateRules.verifySha256("ABCDEF0123", "abcdef0123"))
        assertFalse("非十六进制必须拒绝", ReleaseUpdateRules.verifySha256("z".repeat(64), "z".repeat(64)))
    }

    // ---------- 安装包签名校验（P0-5） ----------

    @Test
    fun signerRuleRejectsUnknownOrMissingCertificate() {
        val official = "0123456789ABCDEF".repeat(4)
        assertTrue(
            "大小写不敏感",
            ReleaseUpdateRules.verifySigner(official, official.uppercase()),
        )
        assertFalse("别的证书必须拒绝", ReleaseUpdateRules.verifySigner(official, "f".repeat(64)))
        assertFalse("读不到签名必须拒绝", ReleaseUpdateRules.verifySigner(official, null))
        assertFalse("空签名必须拒绝", ReleaseUpdateRules.verifySigner(official, "  "))
        assertFalse("期望值非法必须拒绝", ReleaseUpdateRules.verifySigner("not-a-sha", official))
    }

    // ---------- 备用镜像地址（2026-11-02，apk_urls） ----------

    @Test
    fun mirrorUrlAcceptsPublicHttpsOnly() {
        assertEquals(
            "https://cdn.example.com/kai.apk",
            ReleaseUpdateRules.resolveMirrorUrl("https://cdn.example.com/kai.apk"),
        )
        assertNull("http 拒绝", ReleaseUpdateRules.resolveMirrorUrl("http://cdn.example.com/kai.apk"))
        assertNull("带 userinfo 拒绝", ReleaseUpdateRules.resolveMirrorUrl("https://a@b.com/x.apk"))
        assertNull("localhost 拒绝", ReleaseUpdateRules.resolveMirrorUrl("https://localhost/x.apk"))
        assertNull("内网 10.x 拒绝", ReleaseUpdateRules.resolveMirrorUrl("https://10.0.0.8/x.apk"))
        assertNull("内网 192.168 拒绝", ReleaseUpdateRules.resolveMirrorUrl("https://192.168.1.9/x.apk"))
        assertNull("链路本地拒绝", ReleaseUpdateRules.resolveMirrorUrl("https://169.254.169.254/x.apk"))
        assertNull("单标签内网域名拒绝", ReleaseUpdateRules.resolveMirrorUrl("https://mirror/x.apk"))
        assertNull("空值拒绝", ReleaseUpdateRules.resolveMirrorUrl("  "))
    }

    @Test
    fun mirrorListDedupesAndDropsInvalid() {
        val list = ReleaseUpdateRules.resolveMirrorUrls(
            listOf(
                "https://cdn-a.example.com/kai.apk",
                "http://bad.example.com/kai.apk",
                "https://cdn-a.example.com/kai.apk",
                "https://cdn-b.example.com/kai.apk",
            ),
        )
        assertEquals(listOf("https://cdn-a.example.com/kai.apk", "https://cdn-b.example.com/kai.apk"), list)
    }
}
