package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 记忆蒸馏的输出解析（2026-11-02 自动整理）。
 *
 * 模型偶尔会带代码围栏/解释；这里只认 JSON、失败返回 null（调用方保持规则层结果，不丢记忆）。
 */
class MemoryDistillerTest {

    @Test
    fun `parses plain json`() {
        val out = MemoryDistiller.parse(
            """{"preferences":["回答先给结论","用中文"],"corrections":["别再用 npm"]}""",
        )!!
        assertEquals(listOf("回答先给结论", "用中文"), out.preferences)
        assertEquals(listOf("别再用 npm"), out.corrections)
    }

    @Test
    fun `tolerates code fences and surrounding chatter`() {
        val out = MemoryDistiller.parse(
            "整理结果如下：\n```json\n{\"preferences\":[\"用中文\"],\"corrections\":[]}\n```\n完成。",
        )!!
        assertEquals(listOf("用中文"), out.preferences)
        assertEquals(emptyList<String>(), out.corrections)
    }

    @Test
    fun `blank or invalid returns null`() {
        assertNull(MemoryDistiller.parse(null))
        assertNull(MemoryDistiller.parse(""))
        assertNull(MemoryDistiller.parse("没有 JSON"))
        assertNull(MemoryDistiller.parse("{\"preferences\":[],\"corrections\":[]}"))
    }

    @Test
    fun `caps items per category`() {
        val many = (1..40).joinToString(",") { "\"偏好$it\"" }
        val out = MemoryDistiller.parse("""{"preferences":[$many],"corrections":[]}""")!!
        assertEquals(MemoryDistiller.MAX_ITEMS, out.preferences.size)
    }
}
