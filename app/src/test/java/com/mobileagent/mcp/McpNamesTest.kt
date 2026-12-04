package com.mobileagent.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** MCP 暴露名 → 服务器 slug（审批/规则表按服务器归组）。 */
class McpNamesTest {

    @Test
    fun extractsServerSlug() {
        assertEquals("context7", McpNames.serverSlugOfExposedName("mcp__context7__resolve_library_id"))
        assertEquals("my-server", McpNames.serverSlugOfExposedName("mcp__my-server__do_thing"))
    }

    @Test
    fun nonMcpNamesReturnNull() {
        assertNull(McpNames.serverSlugOfExposedName("run_shell"))
        assertNull(McpNames.serverSlugOfExposedName("mcp__"))
        assertNull(McpNames.serverSlugOfExposedName(""))
    }
}
