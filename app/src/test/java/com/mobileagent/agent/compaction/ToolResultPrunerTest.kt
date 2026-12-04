package com.mobileagent.agent.compaction

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolResultPrunerTest {

    @Test
    fun `measure chars counts unicode code points not utf16 units`() {
        assertEquals(2, ToolResultPruner.measureChars("ab"))
        assertEquals(1, ToolResultPruner.measureChars("😀"))
        assertEquals(3, ToolResultPruner.measureChars("a😀b"))
        assertEquals(0, ToolResultPruner.measureChars(""))
    }

    @Test
    fun `short text is not pruned`() {
        assertNull(ToolResultPruner.pruneText("hello", 100))
        assertNull(ToolResultPruner.pruneText("", 100))
    }

    @Test
    fun `long text keeps head and tail with marker`() {
        val head = "H".repeat(100)
        val tail = "T".repeat(100)
        val text = head + "M".repeat(5_000) + tail
        val pruned = ToolResultPruner.pruneText(text, budgetChars = 400)
        assertNotNull(pruned)
        pruned!!
        assertTrue("应包含裁剪标记", pruned.contains("[tool result pruned"))
        assertTrue("应保留开头", pruned.startsWith(head))
        assertTrue("应保留结尾", pruned.endsWith(tail))
        assertTrue(
            "结果应明显短于原文",
            ToolResultPruner.measureChars(pruned) < ToolResultPruner.measureChars(text) / 2,
        )
    }

    @Test
    fun `emoji boundary is never split`() {
        val text = "😀".repeat(2_000)
        val pruned = ToolResultPruner.pruneText(text, budgetChars = 200)!!
        // 没有任何孤立代理项（孤立高位/低位代理会让 codePointCount != 有效字符数）
        var i = 0
        while (i < pruned.length) {
            val cp = pruned.codePointAt(i)
            assertTrue("发现孤立代理项，码点=$cp", Character.isValidCodePoint(cp))
            assertTrue("码点不应是代理区", cp !in 0xD800..0xDFFF)
            i += Character.charCount(cp)
        }
    }

    @Test
    fun `zero budget prunes to empty`() {
        assertEquals("", ToolResultPruner.pruneText("abc", budgetChars = 0))
        assertNull(ToolResultPruner.pruneText("", budgetChars = 0))
    }

    @Test
    fun `tiny budget falls back to head plus marker`() {
        val pruned = ToolResultPruner.pruneText("x".repeat(500), budgetChars = 10)!!
        assertTrue(pruned.endsWith("…"))
        assertTrue(ToolResultPruner.measureChars(pruned) <= 10)
    }

    @Test
    fun `pruneAll reports entries and chars removed`() {
        val texts = listOf(
            "short",
            "y".repeat(3_000),
            "z".repeat(50),
        )
        val result = ToolResultPruner.pruneAll(texts, budgetChars = 100)
        assertEquals(1, result.pruned.size)
        assertEquals(1, result.pruned[0].index)
        assertTrue(result.pruned[0].charsBefore > result.pruned[0].charsAfter)
        assertTrue(result.charsRemoved > 0)
    }

    @Test
    fun `pruneAll with nothing over budget is empty`() {
        val result = ToolResultPruner.pruneAll(listOf("a", "b"), budgetChars = 100)
        assertTrue(result.pruned.isEmpty())
        assertEquals(0, result.charsRemoved)
    }
}
