package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShareHandoffTest {

    @Test
    fun takeReturnsOfferedTextOnce() {
        val handoff = ShareHandoff()
        handoff.offer("帮我总结这段文字")
        assertEquals("帮我总结这段文字", handoff.take())
        assertNull(handoff.take())
    }

    @Test
    fun blankAndNullAreIgnored() {
        val handoff = ShareHandoff()
        handoff.offer(null)
        handoff.offer("")
        handoff.offer("   ")
        assertNull(handoff.take())
    }

    @Test
    fun trimsAndCapsLongText() {
        val handoff = ShareHandoff()
        handoff.offer("  hello  ")
        assertEquals("hello", handoff.take())

        handoff.offer("x".repeat(ShareHandoff.MAX_CHARS + 500))
        assertEquals(ShareHandoff.MAX_CHARS, handoff.take()!!.length)
    }
}
