package com.mobileagent.mcp

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class McpResponseParserTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `parses plain json response`() {
        val body = """{"jsonrpc":"2.0","id":2,"result":{"tools":[]}}"""
        val message = McpResponseParser.extractMessage(json, "application/json", body, 2)
        assertEquals(2, (message!!["id"].toString().trim('"').toInt()))
    }

    @Test
    fun `parses sse response picking matching id`() {
        val body = buildString {
            appendLine("event: message")
            appendLine("""data: {"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18"}}""")
            appendLine()
            appendLine("""data: {"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"echo"}]}}""")
            appendLine()
            appendLine("data: [DONE]")
        }
        val message = McpResponseParser.extractMessage(json, "text/event-stream", body, 2)
        val result = message!!["result"].toString()
        assertEquals(true, result.contains("echo"))
    }

    @Test
    fun `falls back to first result when id absent`() {
        val body = """data: {"jsonrpc":"2.0","result":{"ok":true}}"""
        val message = McpResponseParser.extractMessage(json, "text/event-stream", body, 9)
        assertEquals(true, message!!["result"].toString().contains("ok"))
    }

    @Test
    fun `returns null for unparsable`() {
        assertNull(McpResponseParser.extractMessage(json, "text/html", "<html>", 1))
        assertNull(McpResponseParser.extractMessage(json, null, "", 1))
    }

    @Test
    fun `error responses are readable`() {
        val body = """{"jsonrpc":"2.0","id":3,"error":{"code":-32601,"message":"Method not found: foo"}}"""
        val message = McpResponseParser.extractMessage(json, "application/json", body, 3)
        assertEquals(true, message!!["error"].toString().contains("Method not found"))
    }
}
