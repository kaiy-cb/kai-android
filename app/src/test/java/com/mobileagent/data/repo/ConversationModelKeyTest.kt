package com.mobileagent.data.repo

import org.junit.Assert.*
import org.junit.Test

class ConversationModelKeyTest {

    @Test fun `round trip with custom provider`() {
        val key = ConversationModelKey.format("custom-relay", "gpt-4o-mini")
        assertEquals("custom-relay::gpt-4o-mini", key)
        assertEquals("custom-relay" to "gpt-4o-mini", ConversationModelKey.parse(key))
    }

    @Test fun `blank and garbage fall back to null`() {
        assertNull(ConversationModelKey.parse(null))
        assertNull(ConversationModelKey.parse(""))
        assertNull(ConversationModelKey.parse("no-separator"))
        assertNull(ConversationModelKey.parse("::model"))
        assertNull(ConversationModelKey.parse("provider::"))
    }
}
