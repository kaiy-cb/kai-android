package com.mobileagent.tools.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** WebView 渲染不可用时的静态检查兜底（必须明确"不是截图验收"）。 */
class PreviewHtmlStaticCheckTest {

    @Test
    fun `complete self-contained page passes static check`() {
        val html = """
            <!doctype html>
            <html><head><style>body{}</style></head>
            <body><button id="b">+1</button></body></html>
        """.trimIndent()
        val r = PreviewHtml.staticCheck(html)
        assertTrue(r.ok)
        assertTrue("自包含页面不应报外部资源", r.findings.none { it.contains("外部 http") })
    }

    @Test
    fun `external resources and scripts are reported`() {
        val html = """
            <html><body>
            <script src="https://cdn.example.com/x.js"></script>
            <button>hi</button>
            </body></html>
        """.trimIndent()
        val r = PreviewHtml.staticCheck(html)
        assertTrue(r.ok) // 结构完整
        assertTrue(r.findings.any { it.contains("外部 http") })
        assertTrue(r.findings.any { it.contains("<script>") })
    }

    @Test
    fun `missing structure fails`() {
        val r = PreviewHtml.staticCheck("<div>hi</div>")
        assertFalse(r.ok)
        assertTrue(r.findings.any { it.contains("<html>") })
    }
}
