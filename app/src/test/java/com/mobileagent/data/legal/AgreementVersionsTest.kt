package com.mobileagent.data.legal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 协议版本候选（修复"勾了同意仍提示请先阅读"）：同一个协议在线上历史数据里有
 * `v1-2026-10-17` 和 `2026-10-17` 两种写法，登录时都要能匹配。
 */
class AgreementVersionsTest {

    @Test
    fun `legacy prefixed version also tries stripped form`() {
        val variants = AgreementVersions.variants("v1-2026-10-17")
        assertTrue(variants.contains("v1-2026-10-17"))
        assertTrue(variants.contains("2026-10-17"))
        assertEquals("原样优先", "v1-2026-10-17", variants.first())
    }

    @Test
    fun `plain version also tries v1 prefixed form`() {
        val variants = AgreementVersions.variants("2026-10-17")
        assertEquals("2026-10-17", variants.first())
        assertTrue(variants.contains("v1-2026-10-17"))
    }

    @Test
    fun `blank version falls back to legacy constant`() {
        assertEquals(listOf(LegalVersionFallback.LEGACY), AgreementVersions.variants("  "))
    }

    @Test
    fun `candidates are deduplicated`() {
        val variants = AgreementVersions.variants("2026-10-17")
        assertEquals(variants.size, variants.toSet().size)
    }
}
