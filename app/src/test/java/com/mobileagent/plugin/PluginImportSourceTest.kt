package com.mobileagent.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-11-08：插件链接导入的 GitHub/HTML 识别回归。 */
class PluginImportSourceTest {

    @Test
    fun `github repo page maps to raw manifest candidates`() {
        val c = PluginImportSource.candidates("https://github.com/Ebony-Vinyl/dsh-our-free-model")
        assertEquals(2, c.size)
        assertTrue(c[0].startsWith("https://raw.githubusercontent.com/Ebony-Vinyl/dsh-our-free-model/HEAD/"))
        assertEquals(true, c[0].endsWith("plugin.json"))
        assertEquals(true, c[1].endsWith("kai-plugin.json"))
        assertTrue(PluginImportSource.isGithubRepoPage("https://github.com/Ebony-Vinyl/dsh-our-free-model"))
    }

    @Test
    fun `github blob url maps to raw file url`() {
        val c = PluginImportSource.candidates("https://github.com/me/repo/blob/main/plugins/foo.json")
        assertEquals(listOf("https://raw.githubusercontent.com/me/repo/main/plugins/foo.json"), c)
        assertFalse(PluginImportSource.isGithubRepoPage("https://github.com/me/repo/blob/main/plugins/foo.json"))
    }

    @Test
    fun `plain https json url is used as-is and non-https rejected`() {
        val raw = "https://raw.githubusercontent.com/me/repo/main/plugin.json"
        assertEquals(listOf(raw), PluginImportSource.candidates(raw))
        assertEquals(emptyList<String>(), PluginImportSource.candidates("http://example.com/plugin.json"))
        assertEquals(emptyList<String>(), PluginImportSource.candidates("github.com/me/repo"))
    }

    @Test
    fun `html response is detected as not plugin json`() {
        assertTrue(PluginImportSource.isHtml("<!DOCTYPE html>\n<html><body>x</body></html>"))
        assertTrue(PluginImportSource.isHtml("  <html><head></head></html>"))
        assertFalse(PluginImportSource.isHtml("{\"schema\":1,\"id\":\"x\"}"))
        assertFalse(PluginImportSource.isHtml("   \n"))
    }

    @Test
    fun `github repo hint points to plugin json and code plugin entry`() {
        val hint = PluginImportSource.importHint("https://github.com/Ebony-Vinyl/dsh-our-free-model")
        assertTrue(hint.contains("GitHub 仓库主页"))
        assertTrue(hint.contains("plugin.json"))
        assertTrue(hint.contains("从链接导入"))
    }
}
