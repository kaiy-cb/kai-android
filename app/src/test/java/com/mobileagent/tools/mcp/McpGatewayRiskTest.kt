package com.mobileagent.tools.mcp

import com.mobileagent.tools.ToolRegistry
import com.mobileagent.tools.ToolRisk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SEC-03（审计 P1）：MCP 审批旁路。
 *
 * 背景：内联 `mcp__server__tool` 是 HIGH（每次必问），而网关 `mcp_call` 曾经是 MEDIUM
 * （自动审核档免审）→ 模型先用 LOW 的 mcp_list_tools 拿 schema，再用 mcp_call 静默调用
 * 任意第三方工具。两者必须同级，且 `mcp_call` 不能被"记住 *"永久放开。
 */
class McpGatewayRiskTest {

    @Test
    fun mcpCallIsHighRiskLikeInlineMcpTools() {
        assertEquals(
            "mcp_call 与 mcp__* 必须同级 HIGH，否则网关就是审批旁路",
            ToolRisk.HIGH,
            MCP_CALL_RISK,
        )
    }

    @Test
    fun mcpCallCannotRememberWildcard() {
        assertFalse(
            "一次『记住』若写成 allow mcp_call * = 永久放开所有第三方工具",
            ToolRegistry.allowsWildcardRemember("mcp_call"),
        )
        assertTrue("普通工具仍允许记住", ToolRegistry.allowsWildcardRemember("tap"))
        assertTrue("普通工具仍允许记住", ToolRegistry.allowsWildcardRemember("list_dir"))
    }
}
