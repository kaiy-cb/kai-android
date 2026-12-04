package com.mobileagent.tools.ui

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScreenshotHandlerRegistryTest {
    @Test
    fun unownedScreenshotWithoutDefaultHasNoCallback() {
        val registry = ScreenshotHandlerRegistry()
        assertNull(registry.resolve(null))
        assertNull(registry.resolve(1))
        registry.clear(null)
        assertNull(registry.defaultHandler)
    }

    @Test
    fun defaultCallbackAcceptsBothUnownedAndUnregisteredScreenshots() = runBlocking {
        val registry = ScreenshotHandlerRegistry()
        val received = mutableListOf<Pair<String, String>>()
        registry.set(null) { path, caption -> received += path to caption }
        registry.resolve(null)?.invoke("unowned.png", "debug")
        registry.resolve(99)?.invoke("unregistered.png", "preview")
        assertEquals(listOf("unowned.png" to "debug", "unregistered.png" to "preview"), received)
        registry.clear(null)
        assertNull(registry.resolve(null))
        assertNull(registry.resolve(99))
    }

    @Test
    fun clearingOneSessionPreservesOtherSessionsAndTheDefault() = runBlocking {
        val registry = ScreenshotHandlerRegistry()
        val received = mutableListOf<String>()
        registry.defaultHandler = { _, _ -> received += "default" }
        registry.set(1) { _, _ -> received += "first" }
        registry.set(2) { _, _ -> received += "second" }
        registry.resolve(1)?.invoke("a.png", "")
        registry.resolve(2)?.invoke("b.png", "")
        registry.clear(1)
        registry.resolve(1)?.invoke("c.png", "")
        registry.resolve(2)?.invoke("d.png", "")
        registry.defaultHandler = null
        assertNull(registry.resolve(1))
        registry.resolve(2)?.invoke("e.png", "")
        assertEquals(listOf("first", "second", "default", "second", "second"), received)
    }
}
