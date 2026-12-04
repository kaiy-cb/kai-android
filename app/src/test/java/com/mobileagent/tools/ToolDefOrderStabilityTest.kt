package com.mobileagent.tools

import com.mobileagent.llm.LlmToolDef
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * P1.2 prompt cache：MCP 工具定义必须**稳定排序**（删掉排序测试变红）。
 *
 * 工具定义块是请求里较大且每步不变的一整块；Anthropic 在最后一个工具上打 cache_control
 * （整块缓存）。若顺序随 DB/磁盘扫描顺序抖动，整块缓存每步作废 → 每步多付全价。
 */
class ToolDefOrderStabilityTest {

    private fun def(name: String) = LlmToolDef(
        name = name,
        description = "desc-" + name,
        parametersJson = buildJsonObject { },
    )

    @Test
    fun sortsByNameRegardlessOfInputOrder() {
        val shuffled = listOf(def("zeta"), def("alpha"), def("mcp__b"), def("mcp__a"))
            .shuffled(java.util.Random(42))
        val sorted = stableMcpDefs(shuffled)
        assertEquals(listOf("alpha", "mcp__a", "mcp__b", "zeta"), sorted.map { it.name })
    }

    @Test
    fun sameInputSameOutput() {
        val input = listOf(def("b"), def("a"), def("c"))
        assertEquals(
            stableMcpDefs(input).map { it.name },
            stableMcpDefs(input).map { it.name },
        )
    }

    @Test
    fun keepsContentAndDuplicateOrder() {
        val input = listOf(def("b"), def("a"), def("b"))
        val sorted = stableMcpDefs(input)
        // 稳定排序：同名"b"保持相对顺序（代价是 description 相同，这里只验证不丢条目/不改内容）。
        assertEquals(3, sorted.size)
        assertEquals(listOf("a", "b", "b"), sorted.map { it.name })
        assertEquals("desc-b", sorted.last().description)
    }
}
