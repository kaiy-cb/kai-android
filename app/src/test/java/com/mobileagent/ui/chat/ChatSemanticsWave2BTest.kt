package com.mobileagent.ui.chat

import com.mobileagent.data.repo.FileAttachment
import com.mobileagent.data.repo.MessageAttachments
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave2-B 消息语义/运行状态的纯逻辑单测：
 * 动作互斥、连点去重、发送指纹、语音待消费、证据图投影、导出文件名。
 *
 * 这些逻辑都从 ChatViewModel 抽成了无 Android 依赖的纯函数/小类（JVM 可测），
 * 因为 ViewModel 本身依赖 Hilt/Android，跑不了普通单测。
 */
class ChatSemanticsWave2BTest {

    // ---------------------------------------------------------------- 动作互斥

    @Test
    fun `action gate is single flight per conversation`() {
        val gate = ConversationActionGate()
        assertTrue(gate.tryBegin(1L))
        assertFalse("同一会话第二次必须被拒绝（防双击重试/双重回退）", gate.tryBegin(1L))
        assertTrue(gate.isBusy(1L))
        gate.finish(1L)
        assertFalse(gate.isBusy(1L))
        assertTrue("finish 之后必须能再次进入", gate.tryBegin(1L))
    }

    @Test
    fun `action gate keeps conversations independent`() {
        val gate = ConversationActionGate()
        assertTrue(gate.tryBegin(1L))
        assertTrue("会话 1 的动作不能阻塞会话 2", gate.tryBegin(2L))
        gate.finish(1L)
        assertTrue(gate.isBusy(2L))
        assertFalse(gate.isBusy(1L))
    }

    // ---------------------------------------------------------------- 连点去重

    @Test
    fun `duplicate send inside window is rejected`() {
        val guard = DuplicateSendGuard(windowMs = 1_000L)
        assertTrue(guard.shouldAccept("conv=1|继续", 10_000L))
        assertFalse("1 秒内完全相同的内容视为双击", guard.shouldAccept("conv=1|继续", 10_300L))
        assertTrue("超过窗口后允许再次发送", guard.shouldAccept("conv=1|继续", 11_200L))
    }

    @Test
    fun `different content is accepted immediately`() {
        val guard = DuplicateSendGuard(windowMs = 1_000L)
        assertTrue(guard.shouldAccept("a", 10_000L))
        assertTrue(guard.shouldAccept("b", 10_050L))
    }

    @Test
    fun `clock going backwards is not treated as duplicate`() {
        val guard = DuplicateSendGuard(windowMs = 1_000L)
        assertTrue(guard.shouldAccept("k", 10_000L))
        // 系统时间被调回去：elapsed 为负 → 不能误判成"重复点击"而丢掉用户消息
        assertTrue(guard.shouldAccept("k", 9_000L))
    }

    @Test
    fun `send fingerprint covers conversation text and attachments`() {
        val files = listOf(FileAttachment(name = "a.txt", path = "/sdcard/a.txt", size = 3))
        val base = sendFingerprint(1L, "hello", listOf("abc"), files)
        assertEquals("同输入必须得到同指纹", base, sendFingerprint(1L, "hello", listOf("abc"), files))
        assertNotEquals("不同会话不能当成同一条消息", base, sendFingerprint(2L, "hello", listOf("abc"), files))
        assertNotEquals("文本变化必须换指纹", base, sendFingerprint(1L, "hello!", listOf("abc"), files))
        assertNotEquals("图片变化必须换指纹", base, sendFingerprint(1L, "hello", listOf("abcd"), files))
        assertNotEquals(
            "文件变化必须换指纹",
            base,
            sendFingerprint(1L, "hello", listOf("abc"), listOf(FileAttachment(name = "b.txt", path = "/sdcard/b.txt"))),
        )
    }

    // ---------------------------------------------------------------- 语音待消费

    @Test
    fun `voice pending delivers only newer sequence`() {
        assertTrue(VoicePending.shouldDeliver(2 to "你好", consumedSeq = 1))
        assertFalse("旧 seq 不能重复投递", VoicePending.shouldDeliver(1 to "你好", consumedSeq = 1))
        assertFalse(VoicePending.shouldDeliver(0 to "你好", consumedSeq = 1))
    }

    @Test
    fun `voice pending ignores null and blank`() {
        assertFalse(VoicePending.shouldDeliver(null, consumedSeq = 0))
        assertFalse(VoicePending.shouldDeliver(3 to "   ", consumedSeq = 0))
    }

    // ---------------------------------------------------------------- 证据图投影

    /** 真实形状的 JPEG base64（以 /9j/ 开头，长度像真图）。 */
    private val jpegBase64 =
        "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAP//////////////////////////////////////////////////////////////////////////////////////2wBDAf//////////////////////////////////////////////////////////////////////////////////////wAARCAABAAEDASIAAhEBAxEB/8QAFQABAQAAAAAAAAAAAAAAAAAAAAf/xAAUEAEAAAAAAAAAAAAAAAAAAAAA/9oADAMBAAIQAxAAAAF//8QAFBABAAAAAAAAAAAAAAAAAAAAAP/aAAgBAQABBQJ//8QAFBEBAAAAAAAAAAAAAAAAAAAAAP/aAAgBAwEBPwF//8QAFBEBAAAAAAAAAAAAAAAAAAAAAP/aAAgBAgEBPwF//8QAFBABAAAAAAAAAAAAAAAAAAAAAP/aAAgBAQAGPwJ//8QAFBABAAAAAAAAAAAAAAAAAAAAAP/aAAgBAQABPyF//9oADAMBAAIAAwAAABD/xAAUEQEAAAAAAAAAAAAAAAAAAAAA/9oACAEDAQE/EB//xAAUEQEAAAAAAAAAAAAAAAAAAAAA/9oACAECAQE/EB//xAAUEAEAAAAAAAAAAAAAAAAAAAAA/9oACAEBAAE/EB//2Q=="

    @Test
    fun `evidence projection separates screenshot paths from user base64 images`() {
        val raw = buildJsonArray {
            add(JsonPrimitive(jpegBase64))
            add(JsonPrimitive("/sdcard/KAI/sessions/1/shot-1.png"))
        }.toString()

        // 用户图片（base64）→ 进模型上下文；截图路径 → 只做界面证据（evidenceImages）
        assertEquals(listOf(jpegBase64), MessageAttachments.parseImages(raw))
        assertEquals(listOf("/sdcard/KAI/sessions/1/shot-1.png"), MessageAttachments.imagePaths(raw))
    }

    @Test
    fun `no attachments project to empty evidence`() {
        assertTrue(MessageAttachments.imagePaths(null).isEmpty())
        assertTrue(MessageAttachments.imagePaths("").isEmpty())
        assertTrue(MessageAttachments.imagePaths("[]").isEmpty())
    }

    @Test
    fun `evidence only assistant row detection`() {
        val shot = listOf("/sdcard/KAI/sessions/1/shot-1.png")
        assertTrue("空正文 + 无工具调用 + 有截图路径 = 纯证据行", isEvidenceOnlyAssistantRow("", false, shot))
        assertFalse("有正文的回答不能被当成截图证据行", isEvidenceOnlyAssistantRow("做完了", false, shot))
        assertFalse("带工具调用的消息不能吞掉思考卡", isEvidenceOnlyAssistantRow("", true, shot))
        assertFalse("没有证据图就不是证据行", isEvidenceOnlyAssistantRow("", false, emptyList()))
    }

    // ---------------------------------------------------------------- 导出文件名

    @Test
    fun `export file name sanitizes illegal characters`() {
        assertEquals(
            "KAI-会话-20261025-120000.md",
            exportFileName(title = "", stamp = "20261025-120000"),
        )
        assertTrue(exportFileName("a/b:c*d", "t").startsWith("KAI-a_b_c_d-"))
        assertTrue(exportFileName("a/b:c*d", "t").endsWith(".md"))
    }

    @Test
    fun `export file name truncates long titles`() {
        val name = exportFileName("很".repeat(80), "20261025-120000")
        // KAI- + ≤20 字标题 + -时间戳 + .md
        val titlePart = name.removePrefix("KAI-").substringBefore("-20261025-120000")
        assertTrue("标题必须被截短，避免超长文件名", titlePart.length <= 20)
        assertTrue(name.endsWith(".md"))
    }

    // ---------------------------------------------------------------- 错误展示

    @Test
    fun `structured failure summary is readable in plain text error block`() {
        val structured = "## 本轮未完成\n- 进度：已执行 6 步\n- 卡点：网络超时\n- 下一步：点「继续」"
        val shown = errorTextForDisplay(structured)
        assertFalse("纯文本 ErrorBlock 不应出现 Markdown 标题标记", shown.contains("## "))
        assertFalse("列表符号也不应原样漏出", shown.contains("\n- "))
        assertTrue(shown.contains("本轮未完成"))
        assertTrue(shown.contains("卡点：网络超时"))
        assertTrue(shown.contains("下一步：点「继续」"))
    }

    @Test
    fun `plain error text is only localized not mangled`() {
        assertEquals("任务已停止。", errorTextForDisplay("JobCancellationException: cancelled"))
        assertEquals(
            "网络中断，已生成的内容保留在上面。",
            errorTextForDisplay("网络中断，已生成的内容保留在上面。"),
        )
    }
}
