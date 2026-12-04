package com.mobileagent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Markdown 解析回归测试（Wave2-C）：
 * - blocks 解析只在 text 变化时执行一次（这条不直接测性能，测行为等价）；
 * - 新增 GFM 表格 / 独占一行图片 / 行内链接不破坏原有段落/列表/代码块解析。
 */
class MarkdownParseTest {

    @Test
    fun `code fence keeps language and body`() {
        val blocks = parseMarkdown("```kotlin\nval a = 1\n```")
        assertEquals(1, blocks.size)
        val code = blocks.first() as MdBlock.CodeBlock
        assertEquals("kotlin", code.language)
        assertEquals("val a = 1", code.code)
    }

    @Test
    fun `table is parsed with header and rows`() {
        val text = """
            | 名称 | 状态 |
            | --- | --- |
            | build | ok |
            | test | fail |
        """.trimIndent()
        val blocks = parseMarkdown(text)
        assertEquals(1, blocks.size)
        val table = blocks.first() as MdBlock.Table
        assertEquals(listOf("名称", "状态"), table.header)
        assertEquals(2, table.rows.size)
        assertEquals(listOf("build", "ok"), table.rows[0])
        assertEquals(listOf("test", "fail"), table.rows[1])
    }

    @Test
    fun `separator like line without table header degrades to paragraph`() {
        val blocks = parseMarkdown("| --- | --- |\n| a | b |")
        // 没有合法表头时不能误判成表格（更不允许崩溃/死循环）
        assertTrue(blocks.isNotEmpty())
        assertTrue(blocks.none { it is MdBlock.Table })
    }

    @Test
    fun `image block is parsed`() {
        val blocks = parseMarkdown("看一下结果：\n\n![截图](/sdcard/KAI/shot.png)\n\n完成")
        val image = blocks.filterIsInstance<MdBlock.Image>().firstOrNull()
        assertEquals("/sdcard/KAI/shot.png", image?.src)
        assertEquals("截图", image?.alt)
    }

    @Test
    fun `inline link is parsed into a span with url`() {
        val spans = parseInlineSpans("看 [文档](https://example.com/a) 里的说明")
        val link = spans.firstOrNull { it.link != null }
        assertEquals("文档", link?.text)
        assertEquals("https://example.com/a", link?.link)
        // 前缀/后缀仍是普通文本，不丢内容
        assertEquals("看 ", spans.first().text)
        assertEquals(" 里的说明", spans.last().text)
    }

    @Test
    fun `bold inline code and nested styles keep text`() {
        val spans = parseInlineSpans("**粗体 `代码` 尾**")
        val joined = spans.joinToString("") { it.text }
        assertEquals("粗体 代码 尾", joined)
        assertTrue(spans.any { it.style.bold })
        assertTrue(spans.any { it.style.code })
    }

    @Test
    fun `malformed markdown degrades to text without losing content`() {
        val blocks = parseMarkdown("**未闭合的粗体\n\n```\n未闭合代码块")
        val text = blocks.joinToString("\n") {
            when (it) {
                is MdBlock.Paragraph -> it.text
                is MdBlock.CodeBlock -> it.code
                else -> ""
            }
        }
        assertTrue(text.contains("未闭合的粗体"))
        assertTrue(text.contains("未闭合代码块"))
    }

    @Test
    fun `split table row trims cell whitespace`() {
        assertEquals(listOf("a", "b", "c"), splitTableRow("| a | b | c |"))
        assertEquals(listOf("a", "b"), splitTableRow("a | b"))
    }
}
