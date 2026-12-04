package com.mobileagent.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.EdECPoint
import java.security.spec.EdECPublicKeySpec
import java.security.spec.NamedParameterSpec
import java.math.BigInteger
import java.util.Base64

/** 2026-11-08 反代理 P0-1：云同步响应验签回归。 */
class SyncSignatureTest {

    // 本地 PocketBase 实测生成的测试向量（与 .secrets/anti_proxy_ed25519_test.json 一致）
    private val pubB64 = "RJRBOQXCvD9R+fUWiOEA5ksL69qR3HCe30VOVOp0VxA="
    private val msg = "{\"ok\":true,\"msg\":\"hello\"}"
    private val sigB64 = "2fyG5aCU7VtCxUNht+EOZ5vQiZNsj1PuQ05K26CPGJAHuecmEtv3e0REFgfk+XH1Jej66suxIczgiqm36BIBDQ=="

    @Test
    fun `test vector is a valid ed25519 signature`() {
        val raw = Base64.getDecoder().decode(pubB64)
        // EdECPoint: y = little-endian 后 31 字节的 big-endian 数值，xOdd = 最高位
        val yBytes = raw.copyOfRange(0, 32)
        val xOdd = (yBytes[31].toInt() and 0x80) != 0
        yBytes[31] = (yBytes[31].toInt() and 0x7f).toByte()
        val y = BigInteger(1, yBytes.reversedArray())
        val spec = EdECPublicKeySpec(NamedParameterSpec.ED25519, EdECPoint(xOdd, y))
        val key = KeyFactory.getInstance("Ed25519").generatePublic(spec)
        val verifier = Signature.getInstance("Ed25519")
        verifier.initVerify(key)
        verifier.update(msg.toByteArray())
        assertTrue("服务端签名向量必须能通过标准 Ed25519 验签", verifier.verify(Base64.getDecoder().decode(sigB64)))
    }

    @Test
    fun `missing or invalid signature is never official`() {
        assertFalse(SyncSignature.isOfficial("", sigB64))
        assertFalse(SyncSignature.isOfficial(msg, null))
        assertFalse(SyncSignature.isOfficial(msg, " "))
        assertFalse(SyncSignature.isOfficial(msg, sigB64) { _, _ -> false })
        assertFalse(SyncSignature.isOfficial(msg, sigB64) { _, _ -> null })
        assertTrue(SyncSignature.isOfficial(msg, sigB64) { body, sig ->
            body == msg && sig == sigB64
        })
    }

    @Test
    fun `client wiring is present`() {
        val client = read("app/src/main/java/com/mobileagent/data/remote/KaiAccountClient.kt")
        assertTrue(client.contains("class NonOfficialCloudException"))
        assertTrue(client.contains("postAuthedSync"))
        assertTrue(client.contains("getAuthedSync"))
        // 5 个 sync 写接口 + pull 都要验签
        assertTrue(
            "所有 sync 响应入口都必须验签",
            Regex("SyncSignature\\.isOfficial").findAll(client).count() >= 5,
        )
        assertTrue(client.contains("postAuthedSync(\"/api/kai/sync/push\""))
        assertTrue(client.contains("postAuthedSync(\"/api/kai/sync/delete\""))
        assertTrue(client.contains("postAuthedSync(\"/api/kai/sync/conversations\""))
        assertTrue(client.contains("postAuthedSync(\"/api/kai/sync/blocks\""))
        assertTrue(client.contains("getAuthedSync(path, token)"))

        // 服务端实现不在本仓库（开源版只含客户端），这里只校验客户端 native 验签接线。
        val native = read("app/src/main/cpp/kai_guard.cpp")
        assertTrue(native.contains("nativeVerifyEd25519"))
        assertTrue(native.contains("crypto_sign_open"))
        val cmake = read("app/src/main/cpp/CMakeLists.txt")
        assertTrue(cmake.contains("tweetnacl/tweetnacl.c"))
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
