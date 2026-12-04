package com.mobileagent.tools.memory

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 内存工具组的纯逻辑：maps 解析、类型编解码、扫描命中、工作台接线。 */
class MemoryFormatTest {

    @Test
    fun `parse maps keeps region bounds perms and path`() {
        val text = """
            12c00000-12c40000 rw-p 00000000 00:00 0
            7f0000000000-7f0000010000 r-xp 00000000 fd:01 1234 /system/lib64/libc.so
            7f0000020000-7f0000030000 rw-p 00000000 00:00 0 [anon:libc_malloc]
        """.trimIndent()
        val regions = MemoryFormat.parseMaps(text)
        assertEquals(3, regions.size)
        assertEquals(0x12c00000L, regions[0].start)
        assertEquals(0x40000L, regions[0].size)
        assertTrue(regions[0].anonymous)
        assertTrue(regions[0].writable)
        assertEquals("/system/lib64/libc.so", regions[1].path)
        assertTrue(!regions[1].writable && regions[1].readable)
        assertTrue(regions[2].anonymous)
    }

    @Test
    fun `encode decode round trip for numbers and text`() {
        assertEquals(0x2A, MemoryFormat.decode("u8", MemoryFormat.encode("u8", "42")!!)!!.toInt())
        assertEquals(0x1234, MemoryFormat.decode("u16", MemoryFormat.encode("u16", "4660")!!)!!.toInt())
        assertEquals(305419896, MemoryFormat.decode("u32", MemoryFormat.encode("u32", "305419896")!!)!!.toInt())
        assertEquals("3.5", MemoryFormat.decode("f32", MemoryFormat.encode("f32", "3.5")!!))
        assertEquals("hello", MemoryFormat.decode("utf8", MemoryFormat.encode("utf8", "hello")!!))
        assertNull(MemoryFormat.encode("u32", "not-a-number"))
        assertEquals("abcd", MemoryFormat.toHex(MemoryFormat.parseHex("ab cd")))
    }

    @Test
    fun `find all locates every occurrence up to the limit`() {
        val hay = byteArrayOf(1, 2, 3, 1, 2, 3, 1, 2)
        val needle = byteArrayOf(1, 2)
        assertEquals(listOf(0, 3, 6), MemoryFormat.findAll(hay, needle, 10))
        assertEquals(listOf(0, 3), MemoryFormat.findAll(hay, needle, 2))
        assertTrue(MemoryFormat.findAll(hay, byteArrayOf(9), 10).isEmpty())
    }

    @Test
    fun `ascii needles yield decimal text forms for numeric types only`() {
        // 数值在内存里常以文本存储（环境变量/配置/部分游戏）：u32 扫描要同时给十进制文本形式
        val n1 = MemoryFormat.asciiNeedles("u32", "112233")
        assertEquals(listOf("112233".toByteArray(Charsets.US_ASCII)).map { it.toList() }, n1.map { it.toList() })
        // 十六进制输入也换算成十进制文本（内存里存的是数值的十进制写法；112233 = 0x1B669）
        val n2 = MemoryFormat.asciiNeedles("u32", "0x1B669")
        assertTrue(n2.any { it.toString(Charsets.US_ASCII) == "112233" })
        // 负数
        val n3 = MemoryFormat.asciiNeedles("i32", "-5")
        assertTrue(n3.any { it.toString(Charsets.US_ASCII) == "-5" })
        // 浮点：原样 + 规范化两种
        val n4 = MemoryFormat.asciiNeedles("f32", "3.5")
        assertTrue(n4.any { it.toString(Charsets.US_ASCII) == "3.5" })
        // 文本/字节型本来就在搜原文，不需要额外形式
        assertTrue(MemoryFormat.asciiNeedles("utf8", "abc").isEmpty())
        assertTrue(MemoryFormat.asciiNeedles("bytes", "aabb").isEmpty())
        // 解析不出的值不给形式（避免搜垃圾）
        assertTrue(MemoryFormat.asciiNeedles("u32", "not-a-number").isEmpty())
    }

    @Test
    fun `scan chunk finds needles straddling chunk boundary`() {
        // 块1 结尾 [5,6]、块2 开头 [7,9]：needle [5,6,7] 跨块，只能在拼接视图里找到
        val (hits1, carry1, merged1) = MemoryFormat.scanChunk(ByteArray(0), byteArrayOf(1, 5, 6), byteArrayOf(5, 6, 7), 8)
        assertTrue(hits1.isEmpty())
        assertEquals(listOf<Byte>(5, 6), carry1.toList())
        assertEquals(3, merged1.size)

        val (hits2, carry2, _) = MemoryFormat.scanChunk(carry1, byteArrayOf(7, 9), byteArrayOf(5, 6, 7), 8)
        // 命中起点在本块开头之前 2 字节（上一块尾部）
        assertEquals(listOf(-2), hits2)
        assertEquals(listOf<Byte>(7, 9), carry2.toList())

        // 命中数上限生效
        val (limited, _, _) = MemoryFormat.scanChunk(ByteArray(0), byteArrayOf(1, 1, 1, 1), byteArrayOf(1), 2)
        assertEquals(2, limited.size)
    }

    @Test
    fun `mem ops scan wires dual representation and chunk carry`() {
        // 接线守卫：scan 必须真的用上"文本形式"与"跨块拼接"，否则还是 0 命中老 bug
        val tool = File("src/main/java/com/mobileagent/tools/memory/MemOpsTool.kt").readText()
        assertTrue(tool.contains("asciiNeedles("))
        assertTrue(tool.contains("scanChunk("))
    }

    @Test
    fun `mem ops tool is registered and catalogued`() {
        val registry = File("src/main/java/com/mobileagent/tools/ToolRegistry.kt").readText()
        assertTrue(registry.contains("memOpsTool: com.mobileagent.tools.memory.MemOpsTool"))
        assertTrue(registry.contains("put(memOpsTool.name, memOpsTool)"))
        val catalog = File("src/main/java/com/mobileagent/tools/ToolCatalog.kt").readText()
        assertTrue(catalog.contains("\"mem\" to setOf(\"mem_ops\")"))
        assertTrue(catalog.contains("\"mem\" -> "))
    }
}
