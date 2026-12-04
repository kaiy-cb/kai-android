package com.mobileagent.plugin.code

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodePluginSourceTest {

    @Test
    fun `github repo maps to codeload main then master`() {
        val c = CodePluginSource.zipCandidates("https://github.com/Ebony-Vinyl/dsh-our-free-model")
        assertEquals(
            listOf(
                "https://codeload.github.com/Ebony-Vinyl/dsh-our-free-model/zip/refs/heads/main",
                "https://codeload.github.com/Ebony-Vinyl/dsh-our-free-model/zip/refs/heads/master",
            ),
            c,
        )
    }

    @Test
    fun `github repo supports trailing slash and git suffix`() {
        val c = CodePluginSource.zipCandidates("https://github.com/me/repo.git/")
        assertEquals(
            listOf(
                "https://codeload.github.com/me/repo/zip/refs/heads/main",
                "https://codeload.github.com/me/repo/zip/refs/heads/master",
            ),
            c,
        )
    }

    @Test
    fun `github repo has mirror fallbacks`() {
        val m = CodePluginSource.mirrorCandidates("https://github.com/Ebony-Vinyl/dsh-our-free-model")
        assertTrue(m.size >= 4)
        assertTrue(m.all { it.startsWith("https://ghproxy.net/") || it.startsWith("https://gh-proxy.com/") })
        assertTrue(m.any { it.endsWith("/main.zip") })
        assertEquals(emptyList<String>(), CodePluginSource.mirrorCandidates("https://example.com/plugin.zip"))
    }

    @Test
    fun `zip url passes through and non-https rejected`() {
        assertEquals(listOf("https://example.com/plugin.zip"), CodePluginSource.zipCandidates("https://example.com/plugin.zip"))
        assertEquals(emptyList<String>(), CodePluginSource.zipCandidates("http://example.com/plugin.zip"))
        assertEquals(emptyList<String>(), CodePluginSource.zipCandidates("https://github.com/me/repo/tree/main"))
        assertTrue(CodePluginSource.zipCandidates("https://github.com/me/repo").isNotEmpty())
    }
}
