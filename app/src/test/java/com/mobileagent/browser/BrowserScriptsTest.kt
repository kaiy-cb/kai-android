package com.mobileagent.browser

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserScriptsTest {

    @Test
    fun parsesSnapshotJson() {
        val raw = """
            {"title":"Example Domain","url":"https://example.com/",
             "text":"This domain is for use in illustrative examples.",
             "elements":[{"ref":1,"tag":"a","text":"More information...","type":"","value":"","href":"https://iana.org"}]}
        """.trimIndent()
        val snap = BrowserScripts.parseSnapshot(raw)
        assertNotNull(snap)
        assertEquals("Example Domain", snap!!.title)
        assertEquals(1, snap.elements.size)
        assertEquals("a", snap.elements[0].tag)
        assertEquals(1, snap.elements[0].ref)
        assertTrue(BrowserScripts.renderSnapshot(snap).contains("[1] <a>"))
    }

    @Test
    fun toleratesBrokenOrEmptySnapshot() {
        assertNull(BrowserScripts.parseSnapshot(null))
        assertNull(BrowserScripts.parseSnapshot(""))
        assertNull(BrowserScripts.parseSnapshot("not-json"))
        assertNull(BrowserScripts.parseSnapshot("null"))
    }

    @Test
    fun ignoresElementsWithoutRef() {
        val raw = """{"title":"t","url":"u","text":"x","elements":[{"tag":"a"}]}"""
        val snap = BrowserScripts.parseSnapshot(raw)
        assertNotNull(snap)
        assertTrue(snap!!.elements.isEmpty())
    }

    @Test
    fun inputScriptEscapesQuotesAndNewlines() {
        val js = BrowserScripts.inputScript(3, "a\"b\nc\\d", submit = false)
        // JSON 字符串字面量必须把引号/换行/反斜杠转义，不能截断 JS
        assertTrue(js.contains("\\\""))
        assertTrue(js.contains("\\n"))
        assertTrue(js.contains("\\\\d"))
        assertTrue(js.contains("data-kai-ref=\"3\""))
    }

    @Test
    fun clickScriptUsesRefSelector() {
        val js = BrowserScripts.clickScript(7)
        assertTrue(js.contains("data-kai-ref=\"7\""))
        assertTrue(js.contains("el.click()"))
    }

    @Test
    fun rejectsInvalidRefAndDirection() {
        var threw = false
        runCatching { BrowserScripts.clickScript(0) }.onFailure { threw = true }
        assertTrue(threw)
        threw = false
        runCatching { BrowserScripts.scrollScript("diagonal") }.onFailure { threw = true }
        assertTrue(threw)
    }

    @Test
    fun scrollScriptMovesExpectedDirection() {
        assertTrue(BrowserScripts.scrollScript("down").contains("1 *"))
        assertTrue(BrowserScripts.scrollScript("up").contains("-1 *"))
    }

    @Test
    fun snapshotScriptHasNoTemplateLeaks() {
        val js = BrowserScripts.snapshotScript()
        assertTrue(js.contains("data-kai-ref"))
        assertTrue(js.contains("JSON.stringify"))
        // 确认 Kotlin 模板变量都被正确替换（不应残留 $）
        assertTrue(!js.contains("$" + "MAX_ELEMENTS"))
        assertTrue(!js.contains("$" + "MAX_TEXT"))
    }
}
