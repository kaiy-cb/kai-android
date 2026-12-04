package com.mobileagent.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 插件市场目录解码单测（2026-11-18）：
 * 目录来自服务端（不可信输入）：个别脏条目必须被丢弃而不是拖垮整个目录；
 * 非 https、未知 type、超长描述、重复 id 都要拦。
 */
class PluginMarketTest {

    @Test
    fun `正常目录完整解析`() {
        val raw = """
            {"version": 3, "plugins": [
              {"id": "kai.protocol-analysis", "name": "协议分析实战", "description": "抓包套路",
               "type": "data", "url": "https://plugins.example.com/protocol-analysis.json", "author": "KAI 官方"},
              {"id": "some-tool", "name": "工具集", "type": "code", "url": "https://github.com/a/b"}
            ]}
        """.trimIndent()
        val catalog = PluginMarket.decode(raw)
        assertNotNull(catalog)
        assertEquals(3, catalog!!.version)
        assertEquals(2, catalog.plugins.size)
        assertEquals("data", catalog.plugins[0].type)
        assertEquals("code", catalog.plugins[1].type)
    }

    @Test
    fun `未知字段忽略 脏条目丢弃而不拖垮目录`() {
        val raw = """
            {"version": 1, "extra": true, "plugins": [
              {"id": "ok", "name": "正常", "url": "https://example.com/p.json"},
              {"id": "bad-url", "name": "http 链接", "url": "http://example.com/p.json"},
              {"id": "bad-type", "name": "奇怪类型", "type": "shell", "url": "https://example.com/x"},
              {"id": "", "name": "空 id", "url": "https://example.com/x"},
              {"id": "no-name", "url": "https://example.com/x"},
              {"id": "ok2", "name": "重复 id", "url": "https://example.com/y"},
              {"id": "ok2", "name": "重复 id 第二条", "url": "https://example.com/z"}
            ]}
        """.trimIndent()
        val catalog = PluginMarket.decode(raw)
        assertNotNull(catalog)
        val ids = catalog!!.plugins.map { it.id }
        assertEquals(listOf("ok", "ok2"), ids)
    }

    @Test
    fun `超长描述条目被丢弃`() {
        val longDesc = "x".repeat(301)
        val raw = """{"plugins": [{"id": "a", "name": "A", "description": "$longDesc", "url": "https://e.com/a"}]}"""
        assertNull(PluginMarket.decode(raw)?.plugins?.firstOrNull())
    }

    @Test
    fun `坏 JSON 或空目录返回空`() {
        assertNull(PluginMarket.decode("not json"))
        assertTrue(PluginMarket.decode("""{"plugins": []}""")!!.plugins.isEmpty())
    }

    @Test
    fun `条目数封顶`() {
        val entries = (1..80).joinToString(",") { i ->
            """{"id": "p$i", "name": "P$i", "url": "https://e.com/$i"}"""
        }
        val catalog = PluginMarket.decode("""{"plugins": [$entries]}""")
        assertEquals(PluginMarket.MAX_ENTRIES, catalog!!.plugins.size)
    }

    @Test
    fun `未配置后端时精选目录地址为空`() {
        // 开源版默认没有服务端：不给地址，调用方据此直接隐藏精选区、不发请求。
        assertEquals("", PluginMarket.CATALOG_URL)
    }
}
