package com.mobileagent.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 朗读文本处理的单测。
 *
 * 锁的是"念出来很难听"的几类问题：把 ``` 和 URL 念出来、把表格竖线念成符号、
 * 长文本超过引擎上限被截断。
 */
class SpeechTextTest {

    @Test
    fun `代码块被替换成行数说明而不是念代码`() {
        val md = """
            先看这段：
            ```kotlin
            fun main() {
                println("hi")
            }
            ```
            然后运行。
        """.trimIndent()
        val out = SpeechText.cleanup(md)
        assertFalse(out.contains("println"))
        assertFalse(out.contains("```"))
        assertTrue(out.contains("代码块，3 行"))
    }

    @Test
    fun `行内代码保留内容但去掉反引号`() {
        val out = SpeechText.cleanup("调用 `run_shell` 执行。")
        assertEquals("调用 run_shell 执行。", out)
    }

    @Test
    fun `链接只念文字且裸 URL 不念`() {
        val out = SpeechText.cleanup("见 [官方文档](https://example.com/a?b=1) 和 https://x.y/z 。")
        assertTrue(out.contains("官方文档"))
        assertFalse(out.contains("example.com"))
        assertFalse(out.contains("https://"))
    }

    @Test
    fun `标题与粗体标记不残留`() {
        val out = SpeechText.cleanup("## 结论\n**重要**：可以用。")
        assertFalse(out.contains("##"))
        assertFalse(out.contains("**"))
        assertTrue(out.contains("结论"))
        assertTrue(out.contains("重要"))
    }

    @Test
    fun `表格分隔行被删掉且竖线换成停顿`() {
        val md = """
            | 项目 | 结果 |
            |------|------|
            | 构建 | 通过 |
        """.trimIndent()
        val out = SpeechText.cleanup(md)
        assertFalse(out.contains("---"))
        assertFalse(out.contains("|"))
        assertTrue(out.contains("构建"))
    }

    @Test
    fun `分段不超过上限且优先切在句末`() {
        val text = "第一句话。".repeat(50)
        val chunks = SpeechText.chunk(text, maxChars = 100)
        assertTrue(chunks.size > 1)
        chunks.forEach { assertTrue("片段过长: ${it.length}", it.length <= 100) }
        // 每段都应以句号结尾（切在句子边界）
        chunks.dropLast(1).forEach { assertTrue(it.endsWith("。")) }
    }

    @Test
    fun `超长单句会硬切而不是返回超长片段`() {
        val text = "啊".repeat(1000)
        val chunks = SpeechText.chunk(text, maxChars = 200)
        assertTrue(chunks.size >= 5)
        chunks.forEach { assertTrue(it.length <= 200) }
        assertEquals(1000, chunks.sumOf { it.length })
    }

    @Test
    fun `空内容不产生片段`() {
        assertTrue(SpeechText.prepare("").isEmpty())
        assertTrue(SpeechText.prepare("   \n  ").isEmpty())
    }

    @Test
    fun `prepare 一步完成清理与分段`() {
        val md = "## 结果\n**成功**了。第二句话在这里。第三句话也在这里。第四句话继续。"
        val parts = SpeechText.prepare(md, maxChars = 20)
        assertTrue(parts.isNotEmpty())
        assertTrue(parts.all { it.length <= 20 })
        assertFalse(parts.joinToString("").contains("##"))
        assertFalse(parts.joinToString("").contains("**"))
    }

    @Test
    fun `标识符里的下划线不会被当成斜体删掉`() {
        val out = SpeechText.cleanup("先用 run_shell 跑，再看 build_gradle_kts。")
        assertTrue(out.contains("run_shell"))
        assertTrue(out.contains("build_gradle_kts"))
    }
}
