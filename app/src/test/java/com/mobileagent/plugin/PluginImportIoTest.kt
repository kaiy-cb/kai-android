package com.mobileagent.plugin

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginImportIoTest {

    @Test
    fun `reads utf8 larger than old 256KB limit`() {
        val body = "插件".repeat(100_000)
        val text = PluginImportIo.readUtf8(ByteArrayInputStream(body.toByteArray(Charsets.UTF_8)))

        assertEquals(body, text)
        assertTrue(text.toByteArray(Charsets.UTF_8).size > 256 * 1024)
    }
}
