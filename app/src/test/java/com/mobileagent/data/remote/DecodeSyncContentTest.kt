package com.mobileagent.data.remote

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-11-19「云端有话题但恢复 0 条」根因回归：
 * 服务端 sync_blobs.content 返回三种形态，旧 toString() 全部产不出可解析的 JSON 文本，
 * convCount/convTitle 解析失败 → 真机上传的 10 条话题被当空会话跳过。
 */
class DecodeSyncContentTest {

    private val metaJson = """{"title":"测试话题","count":12,"device":"TestDevice"}"""

    @Test
    fun `形态1 字符串值 取内层 JSON 文本`() {
        val el = Json.parseToJsonElement(Json.encodeToString(kotlinx.serialization.json.JsonPrimitive.serializer(), kotlinx.serialization.json.JsonPrimitive(metaJson)))
        assertEquals(metaJson, KaiAccountClient.decodeSyncContent(el))
    }

    @Test
    fun `形态2 字节数组 按 UTF-8 还原`() {
        // 服务端 []byte 形态：无符号字节值（0-255）
        val bytes = metaJson.toByteArray(Charsets.UTF_8).map { it.toInt() and 0xFF }
        val arrText = "[" + bytes.joinToString(",") + "]"
        val el = Json.parseToJsonElement(arrText)
        assertEquals(metaJson, KaiAccountClient.decodeSyncContent(el))
    }

    @Test
    fun `形态2 中文内容 按 UTF-8 多字节还原`() {
        val text = """{"title":"你好","count":3}"""
        val bytes = text.toByteArray(Charsets.UTF_8).map { it.toInt() and 0xFF }
        val arrText = "[" + bytes.joinToString(",") + "]"
        val el = Json.parseToJsonElement(arrText)
        assertEquals(text, KaiAccountClient.decodeSyncContent(el))
    }

    @Test
    fun `形态3 对象 直接取 JSON 文本`() {
        val el = Json.parseToJsonElement(metaJson)
        val out = KaiAccountClient.decodeSyncContent(el)
        assertTrue(out.contains("\"title\"") && out.contains("12"))
    }

    @Test
    fun `null 与字面量空 安全返回空串`() {
        assertEquals("", KaiAccountClient.decodeSyncContent(null))
        assertEquals("", KaiAccountClient.decodeSyncContent(kotlinx.serialization.json.JsonNull))
    }

    @Test
    fun `非字节数组的普通数字数组 退回原样文本`() {
        // rev 之类语义的普通数组不应被强还原
        val el = Json.parseToJsonElement("[1000000,2000000]")
        assertEquals("[1000000,2000000]", KaiAccountClient.decodeSyncContent(el))
    }
}
