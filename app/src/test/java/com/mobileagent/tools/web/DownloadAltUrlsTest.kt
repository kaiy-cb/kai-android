package com.mobileagent.tools.web

import org.junit.Assert.assertEquals
import org.junit.Test

/** 2026-10-19：慢速下载换源——alt_urls 解析（逗号/换行/分号/空白）与去重。 */
class DownloadAltUrlsTest {

    @Test fun `parses multiple separators and keeps order`() {
        val raw = "https://a.example/f, https://b.example/f\nhttps://c.example/f;https://a.example/f\nftp://bad/f"
        assertEquals(
            listOf("https://a.example/f", "https://b.example/f", "https://c.example/f"),
            parseAltUrls(raw),
        )
    }

    @Test fun `blank and non-http entries are ignored`() {
        assertEquals(emptyList<String>(), parseAltUrls(null))
        assertEquals(emptyList<String>(), parseAltUrls("  , ftp://x , "))
    }
}
