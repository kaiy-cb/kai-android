package com.mobileagent.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalProtocolTest {

    @Test
    fun wrapCommandAppendsMarkerWithExitCode() {
        val wrapped = TerminalProtocol.wrapCommand("ls -la", "tok1")
        assertTrue(wrapped.contains("ls -la"))
        assertTrue(wrapped.contains("echo __KAI_DONE_tok1__$?"))
        assertTrue(wrapped.endsWith("\n"))
    }

    @Test
    fun extractFindsOutputAndExitCode() {
        val raw = "hello\nworld\n__KAI_DONE_Kabc__0\n"
        val r = TerminalProtocol.extract(raw, "Kabc")
        assertTrue(r.completed)
        assertEquals(0, r.exitCode)
        assertEquals("hello\nworld", r.output)
    }

    @Test
    fun extractHandlesNonZeroExit() {
        val r = TerminalProtocol.extract("oops\n__KAI_DONE_KK__127\n", "KK")
        assertTrue(r.completed)
        assertEquals(127, r.exitCode)
        assertFalse(r.ok)
    }

    @Test
    fun extractWithoutMarkerIsTimeout() {
        val r = TerminalProtocol.extract("still running...", "Kmiss")
        assertFalse(r.completed)
        assertEquals(null, r.exitCode)
        assertEquals("still running...", r.output)
    }

    @Test
    fun trimBufferKeepsTail() {
        val text = "a".repeat(10) + "b".repeat(10)
        assertEquals("b".repeat(10), TerminalProtocol.trimBuffer(text, 10))
        assertEquals(text, TerminalProtocol.trimBuffer(text, 100))
    }

    @Test
    fun tailLinesReturnsLastLines() {
        val text = "l1\nl2\nl3\nl4"
        assertEquals("l3\nl4", TerminalProtocol.tailLines(text, 2))
        assertEquals("", TerminalProtocol.tailLines(text, 0))
        assertEquals(text, TerminalProtocol.tailLines(text, 100))
    }

    @Test
    fun tokensAreUnique() {
        assertNotEquals(TerminalProtocol.newToken(), TerminalProtocol.newToken())
    }
}
