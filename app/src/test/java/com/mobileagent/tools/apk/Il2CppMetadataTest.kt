package com.mobileagent.tools.apk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** il2cpp metadata 解析：magic 0xFAB11BAF + version（决定 Unity 代次与 dump 工具版本）。 */
class Il2CppMetadataTest {

    private fun meta(version: Int, magic: Int = Il2CppMetadata.MAGIC): ByteArray {
        val b = ByteArray(64)
        fun put(off: Int, v: Int) {
            b[off] = v.toByte(); b[off + 1] = (v ushr 8).toByte()
            b[off + 2] = (v ushr 16).toByte(); b[off + 3] = (v ushr 24).toByte()
        }
        put(0, magic); put(4, version)
        return b
    }

    @Test
    fun `reads version for supported unity generations`() {
        assertEquals(24, Il2CppMetadata.version(meta(24)))
        assertEquals(31, Il2CppMetadata.version(meta(31)))
        assertTrue(Il2CppMetadata.describe(24).contains("2019"))
        assertTrue(Il2CppMetadata.describe(31).contains("2022"))
    }

    @Test
    fun `wrong magic or short file is rejected`() {
        assertNull(Il2CppMetadata.version(meta(29, magic = 0x12345678)))
        assertNull(Il2CppMetadata.version(ByteArray(4)))
    }
}
