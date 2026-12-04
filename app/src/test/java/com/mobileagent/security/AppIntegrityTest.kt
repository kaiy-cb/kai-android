package com.mobileagent.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AppIntegrityTest {

    @Test
    fun hexFormatsBytesLowercaseWithLeadingZero() {
        assertEquals("00", AppIntegrity.hex(byteArrayOf(0)))
        assertEquals("0f", AppIntegrity.hex(byteArrayOf(0x0F)))
        assertEquals("10", AppIntegrity.hex(byteArrayOf(0x10)))
        assertEquals("ff", AppIntegrity.hex(byteArrayOf(0xFF.toByte())))
        assertEquals("000102ff", AppIntegrity.hex(byteArrayOf(0, 1, 2, 0xFF.toByte())))
    }

    @Test
    fun `开源版默认不内置官方证书指纹`() {
        // 默认空 = 不判定官方证书；自行分发时填入自己的证书指纹。
        assertEquals("", AppIntegrity.EXPECTED_RELEASE_CERT_SHA256)
        assertFalse(AppIntegrity.EXPECTED_RELEASE_CERT_SHA256.any { it !in "0123456789abcdef" })
    }
}
