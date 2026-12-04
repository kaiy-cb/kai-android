package com.mobileagent.data.remote

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SyncProtocolTest {
    @Test
    fun jsonNullCursorTerminatesPaging() {
        assertNull(SyncProtocol.nextCursor(Json.parseToJsonElement("""{"next_cursor":null}""").jsonObject))
        assertNull(SyncProtocol.nextCursor(Json.parseToJsonElement("{}").jsonObject))
        assertEquals("abc123", SyncProtocol.nextCursor(Json.parseToJsonElement("""{"next_cursor":"abc123"}""").jsonObject))
    }

    @Test
    fun mixedConflictKeepsAppliedRevisions() {
        val response = Json.parseToJsonElement("""{
            "conflicts":[{"key":"notes/old.md","rev":3,"content":{"text":"remote"}}],
            "applied":[{"key":"notes/new.md","rev":1}]
        }""").jsonObject
        assertEquals(mapOf("notes/new.md" to 1), SyncProtocol.appliedRevisions(response))
    }
}
