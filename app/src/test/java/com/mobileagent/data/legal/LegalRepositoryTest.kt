package com.mobileagent.data.legal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 云端协议仓库的纯逻辑测试（不联网）：JSON 解析、缓存/云/内置的优先级、旧服务端版本回退。
 */
class LegalRepositoryTest {

    private fun doc(kind: LegalKind, version: String, source: LegalSource, content: String = "x") =
        LegalDoc(kind, kind.title, version, content, source = source)

    @Test
    fun decodeCloudJson_readsAllFields() {
        val body = """{"key":"user_agreement","title":"用户协议","version":"v2-2026-11-01","updated":"2026-11-01","content":"# 协议正文"}"""
        val decoded = LegalDocCodec.decode(LegalKind.USER_AGREEMENT, body)
        assertEquals("v2-2026-11-01", decoded?.version)
        assertEquals("# 协议正文", decoded?.content)
        assertEquals(LegalSource.CLOUD, decoded?.source)
    }

    @Test
    fun decodeRejectsWrongKeyOrEmptyContent() {
        assertNull(LegalDocCodec.decode(LegalKind.USER_AGREEMENT, """{"key":"privacy_policy","content":"x"}"""))
        assertNull(LegalDocCodec.decode(LegalKind.USER_AGREEMENT, """{"key":"user_agreement","content":""}"""))
        assertNull(LegalDocCodec.decode(LegalKind.USER_AGREEMENT, "not-json"))
    }

    @Test
    fun decodeMissingVersion_fallsBackToLegacyVersion_soOldServerStillAccepts() {
        val body = """{"key":"privacy_policy","title":"隐私政策","content":"正文"}"""
        assertEquals(LegalVersionFallback.LEGACY, LegalDocCodec.decode(LegalKind.PRIVACY, body)?.version)
    }

    @Test
    fun selectionPriority_cloudThenCacheThenBuiltin() {
        val builtin = doc(LegalKind.USER_AGREEMENT, "builtin", LegalSource.BUILTIN)
        val cached = doc(LegalKind.USER_AGREEMENT, "cached", LegalSource.CACHE)
        val cloud = doc(LegalKind.USER_AGREEMENT, "cloud", LegalSource.CLOUD)
        assertEquals(LegalSource.CLOUD, LegalDocSelector.pick(cloud, cached, builtin).source)
        assertEquals(LegalSource.CACHE, LegalDocSelector.pick(null, cached, builtin).source)
        assertEquals(LegalSource.BUILTIN, LegalDocSelector.pick(null, null, builtin).source)
    }

    @Test
    fun legacyVersionRetry_onlyForAgreementVersionErrors() {
        assertTrue(LegalVersionFallback.shouldRetryLegacy(Exception("HTTP 403 agreement_required")))
        assertTrue(LegalVersionFallback.shouldRetryLegacy(Exception("agreement_version required")))
        assertTrue(LegalVersionFallback.shouldRetryLegacy(Exception("请先阅读并同意协议")))
        assertFalse(LegalVersionFallback.shouldRetryLegacy(Exception("HTTP 500 server error")))
        assertFalse(LegalVersionFallback.shouldRetryLegacy(null))
    }
}
