package com.mobileagent.data.repo

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageAttachmentsTest {

    @Test
    fun `encode mixes images as strings and files as objects`() {
        val encoded = MessageAttachments.encode(
            imagesBase64 = listOf("IMGDATA1", "IMGDATA2"),
            files = listOf(
                FileAttachment(name = "a.txt", path = "/sdcard/attachments/a.txt", size = 10, content = "hello"),
            ),
        )!!
        val array = kotlinx.serialization.json.Json.parseToJsonElement(encoded) as kotlinx.serialization.json.JsonArray
        assertEquals(3, array.size)
        // 图片保持字符串元素（历史格式不变）
        assertEquals("IMGDATA1", (array[0] as JsonPrimitive).content)
        // 文件是对象元素
        val file = array[2] as kotlinx.serialization.json.JsonObject
        assertEquals("a.txt", (file["name"] as JsonPrimitive).content)
        assertEquals("hello", (file["content"] as JsonPrimitive).content)
    }

    @Test
    fun `encode returns null when empty`() {
        assertNull(MessageAttachments.encode(emptyList(), emptyList()))
    }

    /** 真实形状的图片 base64（1×1 PNG 就有 92 字符；实际截图是几十万字符）。 */
    private val IMG_A = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
    private val IMG_B = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJgggA="

    @Test
    fun `JPEG base64 starting with slash is treated as image (real-phone regression)`() {
        // 真机：相册选 JPEG 压缩后 base64 以 "/9j/" 开头，旧逻辑一见 "/" 就判成路径 → 图片丢失
        val jpeg = "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAP//////////////////////////////////////////////////////////////////////////////////////2wBDAf//////////////////////////////////////////////////////////////////////////////////////wAARCAABAAEDASIAAhEBAxEB/8QAFQABAQAAAAAAAAAAAAAAAAAAAAf/xAAUEAEAAAAAAAAAAAAAAAAAAAAA/9oADAMBAAIQAxAAAAF//8QAFBABAAAAAAAAAAAAAAAAAAAAAP/aAAgBAQABBQJ//8QAFBEBAAAAAAAAAAAAAAAAAAAAAP/aAAgBAwEBPwF//8QAFBEBAAAAAAAAAAAAAAAAAAAAAP/aAAgBAgEBPwF//8QAFBABAAAAAAAAAAAAAAAAAAAAAP/aAAgBAQAGPwJ//8QAFBABAAAAAAAAAAAAAAAAAAAAAP/aAAgBAQABPyF//9oADAMBAAIAAwAAABD/xAAUEQEAAAAAAAAAAAAAAAAAAAAA/9oACAEDAQE/EB//xAAUEQEAAAAAAAAAAAAAAAAAAAAA/9oACAECAQE/EB//xAAUEAEAAAAAAAAAAAAAAAAAAAAA/9oACAEBAAE/EB//2Q=="
        assertTrue(MessageAttachments.looksLikeBase64Image(jpeg))
        assertEquals(listOf(jpeg), MessageAttachments.parseImages("""["$jpeg"]"""))
    }

    @Test
    fun `screenshot file paths are still not images`() {
        val path = "/data/user/0/com.KAI.ai/files/kai-shot-123.png"
        assertFalse(MessageAttachments.looksLikeBase64Image(path))
        assertTrue(MessageAttachments.parseImages("""["$path"]""").isEmpty())
        assertEquals(listOf(path), MessageAttachments.imagePaths("""["$path"]"""))
    }

    @Test
    fun `legacy pure string array still parses as images`() {
        val legacy = "[" + "\"" + IMG_A + "\",\"" + IMG_B + "\"]"
        assertEquals(listOf(IMG_A, IMG_B), MessageAttachments.parseImages(legacy))
        assertTrue(MessageAttachments.parseFiles(legacy).isEmpty())
    }

    @Test
    fun `mixed array parses images and files separately`() {
        val raw = MessageAttachments.encode(
            imagesBase64 = listOf(IMG_A),
            files = listOf(FileAttachment(name = "b.bin", path = "/x/b.bin", size = 2048)),
        )
        assertEquals(listOf(IMG_A), MessageAttachments.parseImages(raw))
        val files = MessageAttachments.parseFiles(raw)
        assertEquals(1, files.size)
        assertEquals("b.bin", files[0].name)
        assertEquals(2048L, files[0].size)
        assertNull(files[0].content)
    }

    @Test
    fun `inline for model embeds text content and path hints`() {
        val inline = MessageAttachments.inlineForModel(
            listOf(
                FileAttachment(name = "notes.txt", path = "/a/notes.txt", size = 20, content = "第一行\n第二行"),
                FileAttachment(name = "video.mp4", path = "/a/video.mp4", size = 10_000_000),
            ),
        )
        assertTrue(inline.contains("【附件：notes.txt（20B）】"))
        assertTrue(inline.contains("第一行"))
        assertTrue(inline.contains("【附件：video.mp4"))
        assertTrue(inline.contains("read_file"))
        assertTrue(inline.contains("/a/video.mp4"))
    }

    @Test
    fun `truncated content notes the full path`() {
        val inline = MessageAttachments.inlineForModel(
            listOf(FileAttachment(name = "big.log", path = "/b/big.log", size = 999, content = "部分", truncated = true)),
        )
        assertTrue(inline.contains("已截断"))
        assertTrue(inline.contains("/b/big.log"))
    }

    @Test
    fun `human size formatting`() {
        assertEquals("512B", FileAttachment(name = "x", size = 512).humanSize())
        assertEquals("1KB", FileAttachment(name = "x", size = 1024).humanSize())
        assertEquals("2.5MB", FileAttachment(name = "x", size = 2_621_440).humanSize())
    }
}
