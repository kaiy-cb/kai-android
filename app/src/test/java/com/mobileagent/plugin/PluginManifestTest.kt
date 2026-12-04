package com.mobileagent.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginManifestTest {

    private fun validJson(
        id: String = "test.plugin",
        prompt: String = "当用户说插件测试时只回复 OK。",
        mcpUrl: String = "https://mcp.example.com/mcp",
    ): String = """
        {
          "schema": 1,
          "id": "$id",
          "name": "测试插件",
          "version": 1,
          "description": "单测用",
          "prompt": "$prompt",
          "skill_refs": ["frida-workflow"],
          "mcp_presets": [{"name": "demo", "url": "$mcpUrl"}]
        }
    """.trimIndent()

    @Test
    fun `valid manifest decodes and validates`() {
        val m = PluginManifestCodec.decode(validJson()).getOrThrow()
        assertEquals("test.plugin", m.id)
        assertEquals(1, m.skillRefs.size)
        assertEquals(1, m.mcpPresets.size)
        assertTrue(PluginManifestCodec.validate(m).isEmpty())
    }

    @Test
    fun `invalid id rejected`() {
        val r = PluginManifestCodec.decode(validJson(id = "Bad ID"))
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("id 非法"))
    }

    @Test
    fun `http mcp rejected`() {
        val r = PluginManifestCodec.decode(validJson(mcpUrl = "http://mcp.example.com/mcp"))
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("https"))
    }

    @Test
    fun `empty capabilities rejected`() {
        val json = """{"schema":1,"id":"test.empty","name":"空插件","version":1}"""
        val r = PluginManifestCodec.decode(json)
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("没有任何能力"))
    }

    @Test
    fun `large manifest and prompt are accepted without fixed size cap`() {
        val prompt = "x".repeat(300_000)
        val r = PluginManifestCodec.decode(validJson(prompt = prompt))
        val manifest = r.getOrThrow()
        assertEquals(prompt.length, manifest.prompt.length)
        assertTrue(PluginManifestCodec.encode(manifest).length > 256 * 1024)
    }

    @Test
    fun `malformed json rejected with readable error`() {
        val r = PluginManifestCodec.decode("{not json")
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("解析失败"))
    }

    @Test
    fun `encode roundtrip`() {
        val m = PluginManifestCodec.decode(validJson()).getOrThrow()
        val again = PluginManifestCodec.decode(PluginManifestCodec.encode(m)).getOrThrow()
        assertEquals(m, again)
    }
}
