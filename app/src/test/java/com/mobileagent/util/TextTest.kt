package com.mobileagent.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextTest {

    @Test
    fun `short text is returned unchanged`() {
        assertEquals("hello", truncateMiddle("hello", 100))
    }

    @Test
    fun `long text keeps head and tail with marker`() {
        val text = "A".repeat(1000) + "B".repeat(1000)
        val result = truncateMiddle(text, 200)
        assertTrue(result.length < 400)
        assertTrue(result.contains("省略"))
        assertTrue(result.startsWith("A"))
        assertTrue(result.endsWith("B"))
    }

    @Test
    fun `duration formatting`() {
        assertEquals("350ms", formatDuration(350))
        assertEquals("1.2s", formatDuration(1234))
    }

    @Test
    fun `byte formatting`() {
        assertEquals("512B", formatBytes(512))
        assertEquals("2KB", formatBytes(2048))
        assertEquals("1.5MB", formatBytes(1572864))
    }
}
