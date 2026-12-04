package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LookScreenHandoffTest {

    @Test
    fun shotIsDeliveredExactlyOnce() {
        LookScreenHandoff.take()
        assertNull(LookScreenHandoff.take())

        LookScreenHandoff.set("/tmp/shot.png")
        assertEquals("/tmp/shot.png", LookScreenHandoff.take())
        assertNull(LookScreenHandoff.take())
    }

    @Test
    fun blankPathIsIgnored() {
        LookScreenHandoff.take()
        LookScreenHandoff.set(null)
        LookScreenHandoff.set("")
        LookScreenHandoff.set("   ")
        assertNull(LookScreenHandoff.take())
    }
}
