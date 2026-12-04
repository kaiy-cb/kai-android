package com.mobileagent.tools.shell

import com.mobileagent.tools.ui.PreviewHtml
import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * preview_html 的**纯逻辑**回归（审计 P0-5）。
 *
 * WebView 离屏渲染本身在 Robolectric 里不可测，所以把"路径解析 / 输入校验 / 视口钳制 / 输出命名"
 * 全部抽到 [PreviewHtml] 里单测；真实的 WebView 那一层只做"读文件 → 画一帧 → 存 PNG"。
 */
class PreviewHtmlSpecTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `relative paths resolve against the workspace`() {
        assertEquals("/sdcard/ws", PreviewHtml.resolveInput(".", "/sdcard/ws", "/sdcard/KAI"))
        assertEquals("/sdcard/ws/index.html", PreviewHtml.resolveInput("index.html", "/sdcard/ws", "/sdcard/KAI"))
        assertEquals("/sdcard/KAI/a.html", PreviewHtml.resolveInput("a.html", null, "/sdcard/KAI"))
        assertEquals("/sdcard/abs/a.html", PreviewHtml.resolveInput("/sdcard/abs/a.html", "/sdcard/ws", "/sdcard/KAI"))
        assertEquals("/sdcard/KAI/x/a.html", PreviewHtml.resolveInput("~/x/a.html", "/sdcard/ws", "/sdcard/KAI"))
        assertNull(PreviewHtml.resolveInput(null, "/sdcard/ws", "/sdcard/KAI"))
        assertNull(PreviewHtml.resolveInput("   ", "/sdcard/ws", "/sdcard/KAI"))
    }

    @Test
    fun `input must be an existing local html file`() {
        val missing = File(tmp.root, "nope.html")
        assertTrue(PreviewHtml.checkInput(missing)?.contains("不存在") == true)

        val dir = File(tmp.root, "site").apply { mkdirs() }
        assertTrue(PreviewHtml.checkInput(dir)?.contains("不是普通文件") == true)

        val txt = File(tmp.root, "a.txt").apply { writeText("x") }
        assertTrue(PreviewHtml.checkInput(txt)?.contains("只支持预览 .html") == true)

        val noExt = File(tmp.root, "Makefile").apply { writeText("x") }
        assertTrue(PreviewHtml.checkInput(noExt)?.contains("扩展名") == true)

        val html = File(tmp.root, "index.html").apply { writeText("<h1>hi</h1>") }
        assertNull(PreviewHtml.checkInput(html))
        val htm = File(tmp.root, "index.htm").apply { writeText("<h1>hi</h1>") }
        assertNull(PreviewHtml.checkInput(htm))
    }

    @Test
    fun `oversized html is rejected instead of being read into memory`() {
        val big = File(tmp.root, "big.html")
        RandomAccessFile(big, "rw").use { it.setLength(PreviewHtml.MAX_HTML_BYTES + 1) }
        val error = PreviewHtml.checkInput(big)
        assertTrue("超限要明确拒绝，实际：$error", error?.contains("太大") == true)
    }

    @Test
    fun `viewport parameters are clamped`() {
        assertEquals(PreviewHtml.Viewport(1080, 1920, 100), PreviewHtml.viewportOf(null, null, null))
        assertEquals(PreviewHtml.Viewport(320, 320, 25), PreviewHtml.viewportOf(1, 1, 1))
        // R2-P1 收紧上限：1440×2560×100%（旧 2160×4096×200% 会分配 ~141MB 位图）
        assertEquals(PreviewHtml.Viewport(1440, 2560, 100), PreviewHtml.viewportOf(99999, 99999, 9999))
        assertEquals(PreviewHtml.Viewport(720, 1280, 50), PreviewHtml.viewportOf(720, 1280, 50))
        assertEquals(
            "上采样也不允许超过 100%（防 OOM）",
            PreviewHtml.Viewport(1080, 1920, 100),
            PreviewHtml.viewportOf(1080, 1920, 200),
        )
    }

    @Test
    fun `preview only accepts files inside the allowed roots`() {
        val workspace = tmp.newFolder("workspace")
        val outside = tmp.newFolder("outside")
        val inside = File(workspace, "index.html").apply { writeText("<h1>x</h1>") }
        val evil = File(outside, "evil.html").apply { writeText("<h1>x</h1>") }
        assertTrue(PreviewHtml.isWithinRoot(workspace.absolutePath, inside))
        assertFalse("工作区外的绝对路径必须拒绝", PreviewHtml.isWithinRoot(workspace.absolutePath, evil))
        assertFalse("根目录未知时按不安全处理", PreviewHtml.isWithinRoot(null, inside))
        // 不存在的路径：canonicalPath 仍能给出规范化路径（不检查存在性），是否"存在"由 checkInput 拒绝；
        // 这里只锁"路径前缀在允许根内"的语义。
        assertTrue(
            PreviewHtml.isWithinRoot(workspace.absolutePath, File(workspace, "missing.html")),
        )
        // 根目录本身允许（"." 解析成工作区根）
        assertTrue(PreviewHtml.isWithinRoot(workspace.absolutePath, workspace))
    }

    @Test
    fun `output file lands in the session dir with a unique png name`() {
        val session = tmp.newFolder("session")
        val out = PreviewHtml.outputFile(session, conversationId = 42, nowMs = 1_700_000_000_000)
        assertEquals(session.absolutePath, out.parentFile?.absolutePath)
        assertTrue(out.name, out.name.startsWith("preview-42-"))
        assertTrue(out.name.endsWith(".png"))
        val other = PreviewHtml.outputFile(session, conversationId = 42, nowMs = 1_700_000_000_001)
        assertFalse("不同时间戳不能互相覆盖", out.name == other.name)
        assertTrue(PreviewHtml.outputFile(session, null, 1).name.startsWith("preview-default-"))
    }
}
