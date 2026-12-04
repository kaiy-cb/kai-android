package com.mobileagent.data.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 多 Key 第一步：api_keys_blob 编解码。
 *
 * 重点钉死两件事：
 * 1) 旧格式（单 Key 字符串）必须能读成 1 把 Key —— 老用户升级不重填；
 * 2) 新格式（数组）顺序保持不变 —— "主 Key 在前、备用按保存顺序"是切换逻辑的前提。
 */
class ApiKeyCodecTest {

    @Test
    fun legacySingleKeyBlob_migratesToSingleItemList() {
        val legacy = """{"deepseek":"cipher-A","my-relay":"cipher-B"}"""
        val decoded = ApiKeyCodec.decode(legacy)
        assertEquals(listOf("cipher-A"), decoded["deepseek"])
        assertEquals(listOf("cipher-B"), decoded["my-relay"])
    }

    @Test
    fun multiKeyBlob_keepsOrder() {
        val v2 = """{"deepseek":["cipher-A","cipher-B","cipher-C"]}"""
        val decoded = ApiKeyCodec.decode(v2)
        assertEquals(listOf("cipher-A", "cipher-B", "cipher-C"), decoded["deepseek"])
    }

    @Test
    fun encodeThenDecode_roundTripsAndDropsEmptyProviders() {
        val input = mapOf(
            "deepseek" to listOf("cipher-A", "cipher-B"),
            "relay" to listOf("cipher-C"),
            "empty" to emptyList(),
        )
        val blob = ApiKeyCodec.encode(input)
        val decoded = ApiKeyCodec.decode(blob)
        assertEquals(listOf("cipher-A", "cipher-B"), decoded["deepseek"])
        assertEquals(listOf("cipher-C"), decoded["relay"])
        assertTrue("空列表不应落库", "empty" !in decoded)
    }

    @Test
    fun malformedBlob_isTreatedAsNoKeys_notCrash() {
        assertTrue(ApiKeyCodec.decode(null).isEmpty())
        assertTrue(ApiKeyCodec.decode("").isEmpty())
        assertTrue(ApiKeyCodec.decode("not-json").isEmpty())
        // 值类型不认识（对象）也不能崩，只是忽略
        assertTrue(ApiKeyCodec.decode("""{"p":{"x":1}}""").isEmpty())
    }

    @Test
    fun mask_onlyLeavesLastFourChars_forUi() {
        assertEquals("••••abcd", ApiKeyCodec.mask("sk-1234567890abcd"))
        assertEquals("••••", ApiKeyCodec.mask("short"))
        assertEquals("", ApiKeyCodec.mask("   "))
    }
}
