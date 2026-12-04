package com.mobileagent.tools.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** JSON 接口字段提取（2026-11-04 用户要求：不要整段原文）。 */
class JsonExtractorTest {

    private val releases = """
        [
          {"tag_name":"v2.1.0","name":"Release 2.1","published_at":"2026-11-01T10:00:00Z",
           "assets":[{"name":"app.apk","browser_download_url":"https://x/app.apk"},
                     {"name":"mapping.txt","browser_download_url":"https://x/mapping.txt"}]},
          {"tag_name":"v2.0.0","name":"Release 2.0","published_at":"2026-10-01T10:00:00Z",
           "assets":[{"name":"app-old.apk","browser_download_url":"https://x/app-old.apk"}]}
        ]
    """.trimIndent()

    @Test
    fun projectsArrayRootWithFieldsAndNestedArray() {
        val p = JsonExtractor.project(
            releases,
            "tag_name,name,published_at,assets[].name",
        )
        assertNotNull(p)
        assertEquals(2, p!!.totalItems)
        assertEquals(2, p.shownItems)
        assertTrue(p.text.contains("tag_name: v2.1.0"))
        assertTrue(p.text.contains("Release 2.1"))
        assertTrue(p.text.contains("app.apk"))
        assertTrue(p.text.contains("mapping.txt"))
        assertTrue(p.text.contains("v2.0.0"))
    }

    @Test
    fun projectsObjectRootAndMissingField() {
        val body = """{"ok":true,"data":{"user":"kai","count":3},"items":[1,2]}"""
        val p = JsonExtractor.project(body, "ok,data.user,data.missing,items[]")
        assertNotNull(p)
        assertTrue(p!!.text.contains("ok: true"))
        assertTrue(p.text.contains("data.user: kai"))
        assertTrue(p.text, p.text.contains("data.missing: （缺失）"))
        assertTrue(p.text, p.text.contains("items[]: 1; 2"))
    }

    @Test
    fun maxItemsCapsOutputAndNotesRemaining() {
        val p = JsonExtractor.project(releases, "tag_name", maxItems = 1)
        assertNotNull(p)
        assertEquals(2, p!!.totalItems)
        assertEquals(1, p.shownItems)
        assertTrue(p.text.contains("还有 1 项"))
    }

    @Test
    fun detectsAndPrettyPrintsJson() {
        assertTrue(JsonExtractor.isJson(releases))
        assertTrue(JsonExtractor.isJson("""{"a":1}"""))
        assertFalse(JsonExtractor.isJson("<html><body>hi</body></html>"))
        assertFalse(JsonExtractor.isJson(""))
        assertNull(JsonExtractor.project("<html>x</html>", "a"))

        val pretty = JsonExtractor.pretty("""{"a":1,"b":[1,2]}""")
        assertNotNull(pretty)
        assertTrue(pretty!!.contains("\"a\": 1"))
        assertTrue(pretty.contains("\n"))
    }
}
