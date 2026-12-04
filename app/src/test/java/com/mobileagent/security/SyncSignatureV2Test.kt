package com.mobileagent.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 2026-11-19 云同步签名 V2（摘要签名）回归。
 *
 * 背景：V1 对响应体本身做 Ed25519，服务端是纯 JS TweetNaCl（约 10KB/s）——换机恢复
 * 5MB 消息块要签 1~2 分钟，客户端必然超时（真机实测首字节 99s）。V2 改成
 * `Ed25519(HMAC-SHA256(body, 公开常量).hex)`：摘要由服务端 Go 侧计算（毫秒级），
 * 只对固定长度摘要签名，耗时与响应体大小无关。
 */
class SyncSignatureV2Test {

    // 服务端 $security.hs256("abc", "kai-sync-v2-hmac-2026") 实测输出（与 Python hmac 一致）
    @Test
    fun `hmac sha256 hex matches server vector`() {
        assertEquals(
            "5e36c55d8c3890f4e99658e1adfe437a9f7be7d56468033a09533e95bf3d6749",
            SyncSignature.hmacSha256Hex("abc", SyncSignature.V2_HMAC_KEY),
        )
    }

    @Test
    fun `v2 verifies hmac digest instead of raw body`() {
        val body = "{\"kind\":\"conv_block\",\"items\":[]}"
        val digest = SyncSignature.hmacSha256Hex(body, SyncSignature.V2_HMAC_KEY)
        var seenMessage = ""
        assertTrue(
            SyncSignature.isOfficial(body, sigB64 = "", sig2B64 = "SIG2") { message, sig ->
                seenMessage = message
                sig == "SIG2"
            },
        )
        assertEquals("V2 必须验的是 HMAC 摘要文本，而不是响应体", digest, seenMessage)
    }

    @Test
    fun `v2 takes precedence and never falls back to v1`() {
        val body = "{\"ok\":true}"
        assertFalse(
            "V2 存在但验签失败时必须拒绝（不能回退用 V1 放行）",
            SyncSignature.isOfficial(body, sigB64 = "SIG1", sig2B64 = "SIG2") { _, _ -> false },
        )
        assertTrue(
            SyncSignature.isOfficial(body, sigB64 = "bad", sig2B64 = "SIG2") { _, _ -> true },
        )
    }

    @Test
    fun `v1 path still works when v2 header absent`() {
        val body = "{\"ok\":true}"
        var seen = ""
        assertTrue(
            SyncSignature.isOfficial(body, sigB64 = "SIG1") { message, sig ->
                seen = message
                sig == "SIG1"
            },
        )
        assertEquals("没有 V2 头时必须回退到 V1 体签名（老服务端兼容）", body, seen)
        assertFalse(SyncSignature.isOfficial(body, sigB64 = null, sig2B64 = null))
    }

    @Test
    fun `client agrees on v2 key and request header`() {
        val client = read("app/src/main/java/com/mobileagent/security/SyncSignature.kt")
        assertTrue(client.contains("V2_HMAC_KEY = \"kai-sync-v2-hmac-2026\""))
        assertTrue(client.contains("HEADER_V2 = \"X-KAI-Sync-Sig2\""))
        assertTrue(client.contains("REQUEST_HEADER = \"X-KAI-Sync-Sig-V\""))

        val account = read("app/src/main/java/com/mobileagent/data/remote/KaiAccountClient.kt")
        assertTrue(
            "同步请求必须声明支持 V2（服务端才敢跳过 V1 体签名）",
            account.contains("SyncSignature.REQUEST_HEADER") && account.contains("SyncSignature.VERSION_V2"),
        )
        assertTrue(
            "所有 sync 响应都要把 sig2 传进验签",
            Regex("isOfficial\\([^)]*sig2\\)").findAll(account).count() >= 5,
        )
        // 服务端实现不在本仓库（开源版只含客户端），服务端侧的一致性由自建后端负责。
    }

    private fun read(path: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile || File(dir, "settings.gradle").isFile) {
                val f = File(dir, path)
                if (f.isFile) return f.readText()
            }
            dir = dir.parentFile
        }
        error("找不到项目文件: $path (cwd=${System.getProperty("user.dir")})")
    }
}
