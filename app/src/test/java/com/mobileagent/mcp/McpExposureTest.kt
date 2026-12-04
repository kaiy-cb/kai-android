package com.mobileagent.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MCP 暴露策略：工具少的服务器内联，工具多的进网关。
 * 实测背景：9 台服务器全内联 = 274 个工具 / 229KB / 每轮 6~7 万 token；
 * 按这个策略分流后，只有小服务器内联，agg(184) 与 mt(49) 走网关。
 */
class McpExposureTest {

    private fun size(name: String, tools: Int, chars: Int) = McpExposure.ServerSize(name, tools, chars)

    @Test
    fun smallServersInlineBigOnesGoToGateway() {
        McpExposure.slimEnabled = false
        try {
        val plan = McpExposure.plan(
            listOf(
                size("deepwiki", 3, 3_000),
                size("context7", 2, 2_000),
                size("exa", 2, 2_000),
                size("gitmcp", 5, 5_000),
                size("mt", 49, 45_000),
                size("agg", 184, 150_000),
            ),
        )
        assertEquals(listOf("context7", "deepwiki", "exa", "gitmcp"), plan.inline.sorted())
        assertEquals(listOf("agg", "mt"), plan.gateway.sorted())
        } finally {
            McpExposure.slimEnabled = true
        }
    }

    @Test
    fun slimModeOnlyInlinesTinyServersAndKeepsBudget() {
        McpExposure.slimEnabled = true
        try {
            val plan = McpExposure.plan(
                listOf(
                    size("deepwiki", 3, 3_000),
                    size("context7", 2, 2_000),
                    size("exa", 2, 2_000),
                    size("gitmcp", 5, 5_000),
                    size("mt", 49, 45_000),
                    size("agg", 184, 150_000),
                ),
            )
            assertEquals(listOf("context7", "deepwiki", "exa"), plan.inline.sorted())
            assertEquals(listOf("agg", "gitmcp", "mt"), plan.gateway.sorted())
            val inlineChars = plan.inline.sumOf { name -> listOf(3_000, 2_000, 2_000)[listOf("deepwiki", "context7", "exa").indexOf(name)] }
            assertTrue("瘦身后内联预算要生效：$inlineChars", inlineChars <= McpExposure.SLIM_INLINE_BUDGET_CHARS)
        } finally {
            McpExposure.slimEnabled = true
        }
    }

    @Test
    fun budgetIsRespectedEvenForManySmallServers() {
        // 100 台小服务器：只要总 schema 超预算，后面的就进网关（不能无限内联）
        val servers = (1..100).map { size("s" + it, 2, 4_000) }
        val plan = McpExposure.plan(servers)
        val inlineChars = plan.inline.size * 4_000
        assertTrue("内联不能超预算：$inlineChars", inlineChars <= McpExposure.INLINE_BUDGET_CHARS)
        assertTrue("超预算的必须进网关", plan.gateway.isNotEmpty())
        assertEquals(100, plan.inline.size + plan.gateway.size)
    }

    @Test
    fun singleToolHogAlwaysGoesToGateway() {
        val plan = McpExposure.plan(listOf(size("agg", McpExposure.PER_SERVER_INLINE_LIMIT + 1, 100)))
        assertTrue(plan.inline.isEmpty())
        assertEquals(listOf("agg"), plan.gateway)
    }

    @Test
    fun emptyInputIsSafe() {
        val plan = McpExposure.plan(emptyList())
        assertTrue(plan.inline.isEmpty() && plan.gateway.isEmpty())
    }
}
