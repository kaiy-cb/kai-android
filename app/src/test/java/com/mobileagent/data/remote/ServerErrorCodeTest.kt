package com.mobileagent.data.remote

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ServerErrorCodeTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Test
    fun extractsCodeFromJsonBody() {
        assertEquals(
            "device_not_bound",
            parseServerErrorCode(json, """{"error":"device not bound","code":"device_not_bound"}"""),
        )
        assertEquals("banned", parseServerErrorCode(json, """{"code":"banned"}"""))
    }

    @Test
    fun handlesMissingOrMalformedBodies() {
        assertNull(parseServerErrorCode(json, ""))
        assertNull(parseServerErrorCode(json, "not json at all"))
        assertNull(parseServerErrorCode(json, """{"error":"no code field"}"""))
        assertNull(parseServerErrorCode(json, """{"code":123}"""))
        assertNull(parseServerErrorCode(json, """{"code":""}"""))
    }

    @Test
    fun detectsBannedBodies() {
        assertEquals(true, bodyIndicatesBanned("""{"error":"account disabled","code":"banned"}"""))
        assertEquals(true, bodyIndicatesBanned("""{"code": "banned"}"""))
        assertEquals(false, bodyIndicatesBanned("""{"code":"device_not_bound"}"""))
        assertEquals(false, bodyIndicatesBanned(""))
    }
}
