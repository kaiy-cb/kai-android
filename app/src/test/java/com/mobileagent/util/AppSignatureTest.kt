package com.mobileagent.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppSignatureTest {

    @Test
    fun `只给自己的后端域附加签名头`() {
        assertTrue(AppSignature.shouldAttachTo("api.example.com", "api.example.com"))
        assertTrue(AppSignature.shouldAttachTo("sub.api.example.com", "api.example.com"))
        assertFalse(AppSignature.shouldAttachTo("api.openai.com", "api.example.com"))
        assertFalse(AppSignature.shouldAttachTo("evil-api.example.com", "api.example.com"))
        // 未配置后端：任何 host 都不附加
        assertFalse(AppSignature.shouldAttachTo("api.example.com", ""))
        assertFalse(AppSignature.shouldAttach("api.openai.com"))
        assertFalse(AppSignature.shouldAttach("api.example.com"))
    }

    @Test
    fun `fingerprint is uppercase hex without colons`() {
        assertEquals("01ABFF", AppSignature.toHex(byteArrayOf(0x01, 0xAB.toByte(), 0xFF.toByte())))
        val fp = AppSignature.fingerprint(byteArrayOf(0x01, 0xAB.toByte(), 0xFF.toByte()))
        assertEquals(64, fp?.length)
        assertEquals("01ABFF", AppSignature.toHex(byteArrayOf(0x01, 0xAB.toByte(), 0xFF.toByte())))
    }

    @Test
    fun `fingerprint rejects empty`() {
        assertNull(AppSignature.fingerprint(null))
        assertNull(AppSignature.fingerprint(ByteArray(0)))
    }
}
