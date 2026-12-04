package com.mobileagent.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** P0-2：请求签名 canonical payload 必须稳定，且覆盖 APK/证书/versionCode。 */
class DeviceSignaturePayloadTest {

    @Test
    fun canonicalIncludesApkCertAndVersionAndNormalizesHex() {
        val s = DeviceSignaturePayload.canonical(
            method = "post",
            path = "/api/kai/run/execute",
            ts = "1762300000000",
            nonce = "n123",
            apkSha256 = "ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789",
            certSha256 = "0123456789ABCDEF".repeat(4),
            versionCode = 149,
        )
        val lines = s.split("\n")
        assertEquals(7, lines.size)
        assertEquals("POST", lines[0])
        assertEquals("/api/kai/run/execute", lines[1])
        assertEquals("1762300000000", lines[2])
        assertEquals("n123", lines[3])
        assertTrue("APK 哈希必须小写", lines[4].all { it.isDigit() || it in 'a'..'f' })
        assertTrue("证书哈希必须小写", lines[5].all { it.isDigit() || it in 'a'..'f' })
        assertEquals("149", lines[6])
    }

    @Test
    fun legacyPayloadOnlyHasFourLinesAndNoIdentity() {
        val s = DeviceSignaturePayload.legacy("get", "/api/kai/me", "1", "n")
        assertEquals("GET\n/api/kai/me\n1\nn", s)
        assertFalse(s.contains("cert"))
    }
}
