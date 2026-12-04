package com.mobileagent.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 网页"可读诊断"的解析与渲染。
 *
 * 背景：验收不该靠截图看图片。console/网络/DOM 这些是**确定性真值**，
 * 但前提是解析不能错 —— 解析错了会出现"看起来通过了其实页面是坏的"。
 */
class BrowserDiagnosticsTest {

    @Test
    fun probeParsingReadsRealScriptOutput() {
        val raw = """
            {"title":"打砖块","url":"http://127.0.0.1:8080/","vw":390,"vh":844,
             "dw":1200,"dh":900,"nodes":210,"clickables":6,"imgs":4,
             "brokenImgs":["http://127.0.0.1:8080/a.png","http://127.0.0.1:8080/b.png"],
             "overflowing":["div#game"],"smallTaps":3,"textLen":120}
        """.trimIndent()
        val p = BrowserDiagnostics.parseProbe(raw)!!
        assertEquals("打砖块", p.title)
        assertEquals(390, p.viewportWidth)
        assertEquals(1200, p.docWidth)
        assertEquals(2, p.brokenImages.size)
        assertEquals(3, p.smallTapTargets)
        assertTrue("文档比视口宽必须判横向溢出", p.horizontalOverflow)
        assertFalse("有文字有元素不能算空白页", p.looksEmpty)
    }

    @Test
    fun probeParsingRejectsGarbageInsteadOfGuessing() {
        assertNull(BrowserDiagnostics.parseProbe(null))
        assertNull(BrowserDiagnostics.parseProbe(""))
        assertNull(BrowserDiagnostics.parseProbe("null"))
        assertNull(BrowserDiagnostics.parseProbe("not json at all"))
    }

    @Test
    fun emptyPageIsDetected() {
        val p = BrowserDiagnostics.parseProbe(
            """{"title":"","url":"about:blank","vw":390,"vh":844,"dw":390,"dh":844,
               "nodes":2,"clickables":0,"imgs":0,"brokenImgs":[],"overflowing":[],"smallTaps":0,"textLen":0}""",
        )!!
        assertTrue(p.looksEmpty)
        assertFalse(p.horizontalOverflow)
    }

    @Test
    fun specParsingWhitelistsTypes() {
        val (ok, err) = BrowserDiagnostics.parseSpecs(
            """[{"type":"selector_exists","selector":"#start"},{"type":"text_contains","text":"分数"}]""",
        )
        assertNull(err)
        assertEquals(2, ok!!.size)

        val (bad, badErr) = BrowserDiagnostics.parseSpecs("""[{"type":"run_my_js","selector":"x"}]""")
        assertNull("不认识的类型必须拒绝（否则等于开任意 JS 口子）", bad)
        assertTrue(badErr!!.contains("不支持的断言类型"))
    }

    @Test
    fun assertionResultsMapBackByIndex() {
        val parsed = BrowserDiagnostics.parseAssertResults(
            """[{"index":0,"pass":true,"detail":"ok"},{"index":1,"pass":false,"detail":"未找到 #start"}]""",
            2,
        )
        assertEquals(2, parsed.size)
        assertTrue(parsed[0].passed)
        assertFalse(parsed[1].passed)
        assertEquals("未找到 #start", parsed[1].detail)
    }

    @Test
    fun nativeVerdictsUseClientBuffers() {
        val consoleErrors = listOf(ConsoleEntry("error", "Uncaught TypeError: x is not a function", "game.js", 12))
        val networkErrors = listOf(NetworkError("http://127.0.0.1:8080/api/score", 500))
        val consoleCheck = BrowserDiagnostics.nativeVerdict(
            AssertSpec("no_console_errors"), consoleErrors, networkErrors,
        )!!
        assertFalse(consoleCheck.passed)
        assertTrue(consoleCheck.detail.contains("1 条 error"))

        val netCheck = BrowserDiagnostics.nativeVerdict(
            AssertSpec("no_network_errors"), consoleErrors, networkErrors,
        )!!
        assertFalse(netCheck.passed)
        assertTrue(netCheck.detail.contains("HTTP 500"))

        // 干净页面要判通过
        assertTrue(
            BrowserDiagnostics.nativeVerdict(AssertSpec("no_console_errors"), emptyList(), emptyList())!!.passed,
        )
        // 非原生类型返回 null，交给 JS 结果
        assertNull(BrowserDiagnostics.nativeVerdict(AssertSpec("selector_exists", "#a"), emptyList(), emptyList()))
    }

    @Test
    fun renderProbeLeadsWithVerdictThenEvidence() {
        val probe = WebProbe(
            title = "打砖块", url = "http://x", viewportWidth = 390, viewportHeight = 844,
            docWidth = 1200, docHeight = 900, nodeCount = 200, clickableCount = 5, imageCount = 4,
            brokenImages = listOf("http://x/a.png"), overflowing = listOf("div#game"),
            smallTapTargets = 2, textLength = 100,
        )
        val report = BrowserDiagnostics.renderProbe(
            probe,
            consoleErrors = listOf(ConsoleEntry("error", "boom", "a.js", 1)),
            networkErrors = listOf(NetworkError("http://x/api", 500)),
        )
        // 先给结论（模型一眼就知道坏没坏），再给证据
        assertTrue(report.contains("结论：发现"))
        assertTrue(report.contains("控制台 1 条 error"))
        assertTrue(report.contains("横向滚动"))
        assertTrue(report.contains("坏图"))
        assertTrue(report.contains("HTTP 500"))
    }

    @Test
    fun renderAssertionsSummarizesPassAndFail() {
        val specs = listOf(
            AssertSpec("selector_exists", "#start"),
            AssertSpec("no_console_errors"),
        )
        val results = listOf(
            AssertionResult(0, true, "找到元素"),
            AssertionResult(-1, false, "2 条 error"),
        )
        val text = BrowserDiagnostics.renderAssertions(specs, results)
        assertTrue(text.contains("✅ 存在元素 #start"))
        assertTrue(text.contains("❌ 控制台无 error"))
        assertTrue(text.contains("总结论：未通过（1/2）"))
        assertTrue("失败要说怎么整改", text.contains("需整改"))
    }

    /**
     * 2026-10-29 真机内测补充：WebView 对没有 viewport meta 的页面会 shrink-to-fit，
     * 文档不横向溢出但整页被缩小（手机上字小难点）。探针必须能识别并给出整改建议。
     */
    @Test
    fun detectsShrunkToFitAndMissingViewportMeta() {
        val raw = """
            {"title":"s","url":"file:///x","vw":1440,"vh":2892,"dw":1440,"dh":2892,
             "nodes":10,"clickables":2,"imgs":0,"brokenImgs":[],"overflowing":[],"smallTaps":0,"textLen":20,
             "hasViewportMeta":false,"scale":0.42,"dpr":2.75}
        """.trimIndent()
        val p = BrowserDiagnostics.parseProbe(raw)!!
        assertTrue("必须是缩小状态", p.shrunkToFit)
        assertTrue("必须识别缺少 viewport meta", !p.hasViewportMeta)
        assertEquals(0.42, p.visualScale, 0.0001)
        assertEquals(2.75, p.devicePixelRatio, 0.0001)
        val text = BrowserDiagnostics.renderProbe(p)
        assertTrue("结论里要点名被缩小：$text", text.contains("缩小"))
        assertTrue("要给整改建议：$text", text.contains("viewport"))
    }

    @Test
    fun normalPageIsNotFlaggedAsShrunk() {
        val raw = """{"title":"ok","url":"file:///y","vw":411,"vh":800,"dw":411,"dh":900,
            "nodes":5,"clickables":1,"imgs":0,"brokenImgs":[],"overflowing":[],"smallTaps":0,"textLen":30,
            "hasViewportMeta":true,"scale":1,"dpr":2.75}"""
        val p = BrowserDiagnostics.parseProbe(raw)!!
        assertTrue("正常页面不能被误判缩小", !p.shrunkToFit)
        val text = BrowserDiagnostics.renderProbe(p)
        assertTrue("正常页面不该出现整改建议：$text", !text.contains("整改建议"))
    }

    @Test
    fun defaultSpecsCoverTheRealFailureModes() {
        val types = BrowserDiagnostics.defaultSpecs().map { it.type }.toSet()
        // 用户真实碰到的：白屏、按钮点不到、页面左右晃、图裂、console 报错
        assertTrue(types.contains("no_console_errors"))
        assertTrue(types.contains("no_network_errors"))
        assertTrue(types.contains("no_horizontal_overflow"))
        assertTrue(types.contains("images_loaded"))
        assertTrue(types.contains("tap_target_min"))
    }
}
