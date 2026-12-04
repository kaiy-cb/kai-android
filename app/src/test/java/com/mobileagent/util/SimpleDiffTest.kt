package com.mobileagent.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SimpleDiffTest {

    @Test
    fun `stat counts added and removed lines`() {
        val s = SimpleDiff.stat(listOf("a", "b", "c"), listOf("a", "x", "c", "d"))
        assertEquals(2, s.added)
        assertEquals(1, s.removed)
    }

    @Test
    fun `identical files produce no diff lines`() {
        val lines = listOf("a", "b", "c")
        val diff = SimpleDiff.unifiedDiff(lines, lines)!!
        assertTrue(diff.none { it.startsWith("+") || it.startsWith("-") })
    }

    @Test
    fun `new file marks everything as added`() {
        val diff = SimpleDiff.unifiedDiff(emptyList(), listOf("hello", "world"))!!
        assertTrue(diff.any { it == "+hello" })
        assertTrue(diff.any { it == "+world" })
        assertEquals(2, SimpleDiff.stat(emptyList(), listOf("hello", "world")).added)
    }

    @Test
    fun `unified diff contains context and hunks`() {
        val old = (1..20).map { "line $it" }
        val new = old.toMutableList().also { it[10] = "line 11 CHANGED" }
        val diff = SimpleDiff.unifiedDiff(old, new)!!
        assertTrue(diff.any { it.startsWith("@@") })
        assertTrue(diff.any { it == "-line 11" })
        assertTrue(diff.any { it == "+line 11 CHANGED" })
        // 上下文行保留（相邻未变行）
        assertTrue(diff.any { it == " line 10" })
        assertTrue(diff.none { it.contains("line 1 ") && it.startsWith("-") && it != "-line 11" })
    }

    @Test
    fun `oversized files return null for caller fallback`() {
        val big = (1..2000).map { "l$it" }
        assertNull(SimpleDiff.unifiedDiff(big, big))
    }

    @Test
    fun `long output is truncated with marker`() {
        val old = (1..800).map { "old $it" }
        val new = (1..800).map { "new $it" } // 全部替换，diff 很长
        val diff = SimpleDiff.unifiedDiff(old, new, maxLines = 1500, maxOutput = 60)!!
        assertTrue(diff.last().contains("已截断"))
        assertTrue(diff.size <= 61)
    }
}
