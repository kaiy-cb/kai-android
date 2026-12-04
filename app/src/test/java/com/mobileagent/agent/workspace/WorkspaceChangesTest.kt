package com.mobileagent.agent.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceChangesTest {

    @Test
    fun `parse numstat handles text and binary files`() {
        val output = "3\t1\tsrc/a.kt\n-\t-\tres/logo.png\n"
        val files = WorkspaceChanges.parseNumstat(output)
        assertEquals(2, files.size)
        assertEquals("src/a.kt", files[0].path)
        assertEquals(3L, files[0].added)
        assertEquals(1L, files[0].deleted)
        assertFalse(files[0].binary)
        assertTrue(files[1].binary)
        assertEquals(0L, files[1].added)
    }

    @Test
    fun `parse numstat normalizes rename paths`() {
        val braceForm = WorkspaceChanges.parseNumstat("2\t0\tsrc/{old => new}/a.kt\n")
        assertEquals("src/new/a.kt", braceForm[0].path)
        val arrowForm = WorkspaceChanges.parseNumstat("2\t0\told/path.kt => new/path.kt\n")
        assertEquals("new/path.kt", arrowForm[0].path)
    }

    @Test
    fun `parse untracked paths`() {
        val output = "?? new.txt\n M src/a.kt\n?? \"with space.md\"\n"
        val untracked = WorkspaceChanges.parseUntracked(output)
        assertEquals(setOf("new.txt", "with space.md"), untracked)
    }

    @Test
    fun `build hunks keeps context for a simple edit`() {
        val before = listOf("a", "b", "c", "d", "e")
        val after = listOf("a", "B", "c", "d", "e")
        val (hunks, coarse) = WorkspaceChanges.buildHunks(before, after)
        assertFalse(coarse)
        assertEquals(1, hunks.size)
        val lines = hunks[0].lines
        assertTrue(lines.contains(" a"))
        assertTrue(lines.contains("-b"))
        assertTrue(lines.contains("+B"))
        assertTrue(lines.contains(" c"))
    }

    @Test
    fun `build hunks for pure insert`() {
        val (hunks, coarse) = WorkspaceChanges.buildHunks(emptyList(), listOf("x", "y"))
        assertFalse(coarse)
        assertEquals(1, hunks.size)
        assertEquals(0, hunks[0].oldLines)
        assertEquals(2, hunks[0].newLines)
        assertEquals(listOf("+x", "+y"), hunks[0].lines)
    }

    @Test
    fun `large files fall back to coarse diff`() {
        val before = List(3_000) { "old-$it" }
        val after = List(3_000) { "new-$it" }
        val (hunks, coarse) = WorkspaceChanges.buildHunks(before, after)
        assertTrue(coarse)
        assertEquals(1, hunks.size)
        assertTrue(hunks[0].lines.first().startsWith("-old-0"))
    }

    @Test
    fun `parse unified diff extracts hunks`() {
        val diff = "@@ -1,3 +1,4 @@\n a\n-b\n+B\n c\n+d\n"
        val hunks = WorkspaceChanges.parseUnifiedDiff(diff)
        assertEquals(1, hunks.size)
        val hunk = hunks[0]
        assertEquals(1, hunk.oldStart)
        assertEquals(3, hunk.oldLines)
        assertEquals(1, hunk.newStart)
        assertEquals(4, hunk.newLines)
        assertTrue(hunk.lines.contains("-b"))
        assertTrue(hunk.lines.contains("+B"))
        assertTrue(hunk.lines.contains("+d"))
    }

    @Test
    fun `binary detection and line splitting`() {
        assertTrue(WorkspaceChanges.isBinary(byteArrayOf(1, 0, 2)))
        assertFalse(WorkspaceChanges.isBinary("hello".toByteArray()))
        assertEquals(listOf("a", "b"), WorkspaceChanges.splitLines("a\nb\n"))
        assertEquals(listOf("a", "", "b"), WorkspaceChanges.splitLines("a\n\nb"))
        assertTrue(WorkspaceChanges.splitLines("").isEmpty())
    }
}
