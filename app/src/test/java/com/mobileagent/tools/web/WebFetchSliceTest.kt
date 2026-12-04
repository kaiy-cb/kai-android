package com.mobileagent.tools.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** web_fetch 分段读取（2026-11-04 用户反馈"抓取截断会不会丢信息"）。 */
class WebFetchSliceTest {

    private val text = (1..100).joinToString("") { it.toString().last().toString() }

    @Test
    fun slicesSequentiallyAndReportsNextOffset() {
        val first = WebFetchSlice.slice(text, offset = 0, maxChars = 30)
        assertEquals(0, first.offset)
        assertEquals(30, first.text.length)
        assertEquals(text.length, first.total)
        assertEquals(30, first.nextOffset)

        val second = WebFetchSlice.slice(text, offset = 30, maxChars = 30)
        assertEquals(30, second.offset)
        assertEquals(text.substring(30, 60), second.text)
        assertEquals(60, second.nextOffset)

        val last = WebFetchSlice.slice(text, offset = 90, maxChars = 30)
        assertEquals(text.substring(90), last.text)
        assertNull("读完不应再给 nextOffset", last.nextOffset)
    }

    @Test
    fun offsetIsClampedAndHugeMaxCharsReadsRest() {
        val past = WebFetchSlice.slice(text, offset = 999, maxChars = 30)
        assertEquals(text.length, past.offset)
        assertEquals("", past.text)
        assertNull(past.nextOffset)

        val all = WebFetchSlice.slice(text, offset = 40, maxChars = 1_000_000)
        assertEquals(text.substring(40), all.text)
        assertNull(all.nextOffset)
    }
}
