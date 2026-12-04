package com.mobileagent.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryFormatTest {

    @Test
    fun blankMemoryIsNotInjected() {
        assertNull(MemoryFormat.renderForPrompt(null))
        assertNull(MemoryFormat.renderForPrompt(""))
        assertNull(MemoryFormat.renderForPrompt("   \n  "))
    }

    @Test
    fun shortMemoryIsInjectedAsIs() {
        val text = "# 记忆\n- 用户偏好中文"
        assertEquals(text, MemoryFormat.renderForPrompt(text, maxChars = 1000))
    }

    @Test
    fun longMemoryIsTruncatedAtLineBoundaryWithNotice() {
        val line = "- " + "记".repeat(50)
        val raw = (1..200).joinToString("\n") { line + it }
        val rendered = MemoryFormat.renderForPrompt(raw, maxChars = 300)!!
        assertTrue(rendered.length < raw.length)
        assertTrue(rendered.contains("超出注入预算"))
        assertTrue(rendered.contains("read_file"))
    }

    @Test
    fun appendEntryCreatesHeaderAndBullet() {
        val out = MemoryFormat.appendEntry(null, "用户习惯用中文短句", "2026-10-23")
        assertTrue(out.contains(MemoryFormat.HEADER.trim()))
        assertTrue(out.contains("- 2026-10-23：用户习惯用中文短句"))
        assertEquals(1, MemoryFormat.countEntries(out))
    }

    @Test
    fun appendEntryDeduplicatesIdenticalBullet() {
        val first = MemoryFormat.appendEntry(null, "同一件事", "2026-10-23")
        val second = MemoryFormat.appendEntry(first, "同一件事", "2026-10-24")
        assertEquals(first, second)
    }

    @Test
    fun appendEntryCollapsesWhitespaceAndCaps() {
        val out = MemoryFormat.appendEntry(null, "  a\n\n b   c  ", "2026-10-23")
        assertTrue(out.contains("- 2026-10-23：a b c"))
        val huge = "x".repeat(MemoryFormat.MAX_ENTRY_CHARS + 100)
        val capped = MemoryFormat.appendEntry(null, huge, "2026-10-23")
        val bullet = capped.lineSequence().first { it.startsWith("- ") }
        assertEquals(MemoryFormat.MAX_ENTRY_CHARS, bullet.substringAfter("：").length)
    }

    @Test
    fun countEntriesIgnoresHeaderAndComments() {
        val raw = MemoryFormat.HEADER + "\n- 一\n# 注释\n- 二\n"
        assertEquals(2, MemoryFormat.countEntries(raw))
    }

    @Test
    fun entriesParseBulletsAndRemoveEntryDeletesOnlyThatOne() {
        // 记忆中心逐条展示/删除（2026-11-02）：只删匹配的那一条，标题和其它条目保留。
        val raw = MemoryFormat.HEADER + "\n- 2026-11-02：回答先给结论\n- 2026-11-02：用中文\n"
        assertEquals(listOf("2026-11-02：回答先给结论", "2026-11-02：用中文"), MemoryFormat.entries(raw))

        val after = MemoryFormat.removeEntry(raw, "2026-11-02：用中文")
        assertFalse(after.contains("用中文"))
        assertTrue(after.contains("回答先给结论"))
        assertEquals(1, MemoryFormat.countEntries(after))

        // 归一化比较：标点/空白不同也应能删掉
        val after2 = MemoryFormat.removeEntry(raw, "2026-11-02 用中文")
        assertFalse(after2.contains("用中文"))
    }

    @Test
    fun dedupeBulletsRemovesExactDuplicatesButKeepsHeader() {
        // 自动整理（2026-11-02）：长期记忆里完全重复的条目只留一条，标题/注释不动。
        val raw = MemoryFormat.HEADER +
            "\n- 2026-11-02：回答先给结论\n- 2026-11-02：用中文\n- 2026-11-02 回答先给结论\n"
        val deduped = MemoryFormat.dedupeBullets(raw)
        assertEquals(2, MemoryFormat.countEntries(deduped))
        assertTrue(deduped.contains("# KAI 长期记忆"))
        assertTrue(deduped.contains("用中文"))
    }
}
