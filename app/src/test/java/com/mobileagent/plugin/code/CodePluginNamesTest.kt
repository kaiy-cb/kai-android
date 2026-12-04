package com.mobileagent.plugin.code

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodePluginNamesTest {

    @Test
    fun `exposed name is model-safe and stable`() {
        val n = CodePluginNames.exposedName("kai-plugin-hello", "plugin_hello")
        assertEquals("plugin_kai_plugin_hello_plugin_hello", n)
        assertTrue(n.matches(Regex("^[a-z][a-z0-9_]{0,63}$")))
        // 同输入稳定，不同插件/工具不撞名
        assertEquals(n, CodePluginNames.exposedName("kai-plugin-hello", "plugin_hello"))
        assertNotEquals(n, CodePluginNames.exposedName("kai-plugin-hello", "plugin_bye"))
        assertNotEquals(n, CodePluginNames.exposedName("other", "plugin_hello"))
    }

    @Test
    fun `unsafe characters are cleaned and length capped`() {
        val n = CodePluginNames.exposedName("KAI/Plugin", "do:thing")
        assertEquals("plugin_kai_plugin_do_thing", n)
        assertTrue(n.matches(Regex("^[a-z][a-z0-9_]{0,63}$")))
        val long = CodePluginNames.exposedName("a".repeat(80), "b".repeat(80))
        assertTrue(long.length <= 64)
        assertTrue(long.matches(Regex("^[a-z][a-z0-9_]{0,63}$")))
    }

    @Test
    fun `manifest serialization roundtrips`() {
        val meta = CodePluginMeta(id = "kai-plugin-hello", name = "hello", enabled = true, tools = listOf("plugin_hello"))
        val text = kotlinx.serialization.json.Json.encodeToString(CodePluginMeta.serializer(), meta)
        val back = kotlinx.serialization.json.Json.decodeFromString(CodePluginMeta.serializer(), text)
        assertEquals(meta, back)
    }
}
