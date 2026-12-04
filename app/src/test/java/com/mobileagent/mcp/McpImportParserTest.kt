package com.mobileagent.mcp

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpImportParserTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `parses claude desktop style mcpServers`() {
        val raw = """
            {
              "mcpServers": {
                "weather": { "url": "https://mcp.example.com/weather" },
                "search": {
                  "url": "https://mcp.example.com/search",
                  "headers": { "Authorization": "Bearer token123" }
                }
              }
            }
        """.trimIndent()
        val result = McpImportParser.parse(json, raw)
        assertEquals(2, result.entries.size)
        val weather = result.entries.first { it.name == "weather" }
        assertEquals("https://mcp.example.com/weather", weather.url)
        val search = result.entries.first { it.name == "search" }
        assertNotNull(search.headersJson)
        assertTrue(search.headersJson!!.contains("Bearer token123"))
    }

    @Test
    fun `parses array format`() {
        val raw = """[{"name":"a","url":"https://a.example/mcp"},{"name":"b","url":"https://b.example/mcp"}]"""
        val result = McpImportParser.parse(json, raw)
        assertEquals(listOf("a", "b"), result.entries.map { it.name })
    }

    @Test
    fun `parses single server object`() {
        val raw = """{"name":"solo","url":"https://solo.example/mcp"}"""
        val result = McpImportParser.parse(json, raw)
        assertEquals(1, result.entries.size)
        assertEquals("solo", result.entries[0].name)
    }

    @Test
    fun `skips command based stdio servers with explanation`() {
        val raw = """
            {
              "mcpServers": {
                "local": { "command": "npx", "args": ["-y", "some-mcp"] },
                "remote": { "url": "https://remote.example/mcp" }
              }
            }
        """.trimIndent()
        val result = McpImportParser.parse(json, raw)
        assertEquals(1, result.entries.size)
        assertEquals("remote", result.entries[0].name)
        assertEquals(1, result.skipped.size)
        assertTrue(result.skipped[0].contains("local"))
        assertTrue(result.skipped[0].contains("stdio"))
    }

    @Test
    fun `skips entries without url`() {
        val raw = """{"mcpServers": {"broken": {"foo": "bar"}}}"""
        val result = McpImportParser.parse(json, raw)
        assertEquals(0, result.entries.size)
        assertEquals(1, result.skipped.size)
        assertTrue(result.skipped[0].contains("缺少 url"))
    }

    @Test
    fun `returns error for malformed json`() {
        val result = McpImportParser.parse(json, "not json at all")
        assertNotNull(result.error)
        assertTrue(result.error!!.contains("JSON 解析失败"))
    }

    @Test
    fun `returns error when no mcpServers field`() {
        val result = McpImportParser.parse(json, """{"somethingElse": 1}""")
        assertNotNull(result.error)
        assertTrue(result.error!!.contains("mcpServers"))
    }

    @Test
    fun `accepts serverUrl alias`() {
        val raw = """{"mcpServers": {"alias": {"serverUrl": "https://alias.example/mcp"}}}"""
        val result = McpImportParser.parse(json, raw)
        assertEquals(1, result.entries.size)
        assertEquals("https://alias.example/mcp", result.entries[0].url)
    }
}
