package com.mobileagent.data.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 图片槽位里混着两种东西：**用户图片的 base64** 和 **工具截图的文件路径**。
 *
 * 真雷（已拆）：parseImages 原来原样返回所有字符串，不做任何校验。
 * 一旦有人让截图进上下文，就会把 `data:image/jpeg;base64,/data/user/0/.../kai-x.png`
 * 这种垃圾发给上游 —— 静默失败，很难查。现在按形态区分，宁严勿松。
 */
class ImageSlotValidationTest {

    /**
     * 真实形状的 base64：两条不同的 1×1 PNG 编码（96 字符）。
     * 注意**不能靠 take() 截断**来造数据——截断后的 base64 结尾落在字符中间，
     * 本来就不是合法 base64，会被校验正确地拒掉（我第一版就这么错过）。
     */
    private val IMG_A = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
    private val IMG_B = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJgggA="

    private fun fakeBase64(): String = IMG_A

    @Test
    fun acceptsRealLookingBase64() {
        assertTrue(MessageAttachments.looksLikeBase64Image(fakeBase64()))
    }

    @Test
    fun rejectsFilePaths() {
        // 这正是截图消息里存进去的东西
        assertFalse(MessageAttachments.looksLikeBase64Image("/data/user/0/com.KAI.ai/files/shots/kai-20261015-120000-123.png"))
        assertFalse(MessageAttachments.looksLikeBase64Image("/sdcard/Pictures/Screenshots/x.png"))
        assertFalse(MessageAttachments.looksLikeBase64Image("C:\\Users\\x\\a.jpg"))
    }

    @Test
    fun rejectsShortOrDirtyStrings() {
        assertFalse("太短的不像图", MessageAttachments.looksLikeBase64Image("abcd"))
        assertFalse("带换行的不是纯 base64", MessageAttachments.looksLikeBase64Image(IMG_A + "\n" + IMG_B))
        assertFalse("空格不是 base64 字符", MessageAttachments.looksLikeBase64Image(IMG_A.dropLast(1) + " "))
        assertFalse("data URI 前缀不该出现在这里", MessageAttachments.looksLikeBase64Image("data:image/jpeg;base64," + fakeBase64()))
    }

    @Test
    fun parseImagesOnlyReturnsBase64() {
        // 混合槽位：一张真图 + 一张截图路径 → 只发图，路径必须被排除
        val raw = MessageAttachments.encode(listOf(IMG_A, "/sdcard/shots/x.png"), emptyList())
        val images = MessageAttachments.parseImages(raw)
        assertEquals("只应返回图片 base64", 1, images.size)
        assertEquals(IMG_A, images.first())
    }

    @Test
    fun imagePathsOnlyReturnsPaths() {
        val raw = MessageAttachments.encode(listOf(IMG_A, "/sdcard/shots/x.png"), emptyList())
        assertEquals(listOf("/sdcard/shots/x.png"), MessageAttachments.imagePaths(raw))
    }

    @Test
    fun emptyAndNullAreHandled() {
        assertTrue(MessageAttachments.parseImages(null).isEmpty())
        assertTrue(MessageAttachments.parseImages("").isEmpty())
        assertTrue(MessageAttachments.imagePaths(null).isEmpty())
    }

    @Test
    fun onlyFileObjectsYieldsNothing() {
        // 只有文件附件（没有图片）时两种解析都应为空，不能把文件对象当图片
        val raw = MessageAttachments.encode(emptyList(), listOf(FileAttachment(name = "a.txt", size = 10)))
        assertTrue(MessageAttachments.parseImages(raw).isEmpty())
        assertTrue(MessageAttachments.imagePaths(raw).isEmpty())
    }
}
