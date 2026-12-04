package com.mobileagent.plugin

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PluginStoreTest {

    private val dir: File = Files.createTempDirectory("plugin-store-test").toFile()
    private val store = PluginStore(File(dir, "plugins/plugins.json"))

    @After
    fun cleanup() {
        dir.deleteRecursively()
    }

    private fun entry(id: String, builtin: Boolean = false, enabled: Boolean = false) = PluginEntry(
        manifest = PluginManifest(id = id, name = "插件" + id, prompt = "提示词", version = 1),
        enabled = enabled,
        builtin = builtin,
        installedAt = 1L,
        source = if (builtin) "内置" else "测试",
    )

    @Test
    fun `save and load roundtrip across instances`() {
        val list = listOf(entry("a"), entry("b", builtin = true, enabled = true))
        store.save(list)
        val reloaded = PluginStore(File(dir, "plugins/plugins.json")).load()
        assertEquals(2, reloaded.size)
        assertEquals("a", reloaded[0].manifest.id)
        assertTrue(reloaded[1].builtin)
        assertTrue(reloaded[1].enabled)
    }

    @Test
    fun `missing file returns empty`() {
        assertTrue(store.load().isEmpty())
    }

    @Test
    fun `corrupt file returns empty and keeps app alive`() {
        val f = File(dir, "plugins/plugins.json")
        f.parentFile.mkdirs()
        f.writeText("{broken json")
        assertTrue(PluginStore(f).load().isEmpty())
    }

    @Test
    fun `overwrite replaces old content`() {
        store.save(listOf(entry("a")))
        store.save(listOf(entry("c")))
        val reloaded = store.load()
        assertEquals(listOf("c"), reloaded.map { it.manifest.id })
    }

    @Test
    fun `builtin flag and source persist`() {
        store.save(listOf(entry("x", builtin = true)))
        val e = store.load().single()
        assertTrue(e.builtin)
        assertFalse(e.enabled)
        assertEquals("内置", e.source)
    }
}
