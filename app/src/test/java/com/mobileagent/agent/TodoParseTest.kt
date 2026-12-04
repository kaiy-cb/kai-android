package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TodoParseTest {

    @Test
    fun `parses todo_write arguments`() {
        val args = """
            {"todos":[
              {"text":"查看目录","status":"done"},
              {"text":"下载文件","status":"in_progress"},
              {"text":"解压并安装","status":"pending"}
            ]}
        """.trimIndent()
        val items = AgentLoop.parseTodos(args)
        assertEquals(3, items?.size)
        assertTrue(items!![0].isDone)
        assertTrue(items[1].isInProgress)
        assertTrue(!items[2].isDone && !items[2].isInProgress)
        assertEquals("下载文件", items[1].text)
    }

    @Test
    fun `returns null for malformed or empty`() {
        assertNull(AgentLoop.parseTodos("not json"))
        assertNull(AgentLoop.parseTodos("{}"))
        assertNull(AgentLoop.parseTodos("""{"todos":[]}"""))
        assertNull(AgentLoop.parseTodos("""{"todos":[{"status":"done"}]}"""))
    }

    @Test
    fun `tolerates missing status`() {
        val items = AgentLoop.parseTodos("""{"todos":[{"text":"只有文本"}]}""")
        assertEquals(1, items?.size)
        assertEquals("pending", items!![0].status)
    }

    @Test
    fun `normalizes common status synonyms`() {
        // 真机（0.1.10）：模型把完成写成 completed，旧解析只认 done →
        // 第一步显示成待办、第二步却在转圈（用户看到"第一条没走就跳第二条"）。
        val items = AgentLoop.parseTodos(
            """{"todos":[
              {"text":"侦察","status":"completed"},
              {"text":"搭建","status":"In-Progress"},
              {"text":"收尾","status":"done"},
              {"text":"未知","status":"whatever"}
            ]}""",
        )
        assertEquals(4, items?.size)
        assertTrue(items!![0].isDone)
        assertTrue(items[1].isInProgress)
        assertTrue(items[2].isDone)
        assertFalse(items[3].isDone)
        assertFalse(items[3].isInProgress)
        assertEquals("pending", items[3].status)
    }
}
