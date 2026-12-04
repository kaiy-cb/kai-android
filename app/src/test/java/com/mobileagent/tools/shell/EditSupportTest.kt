package com.mobileagent.tools.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * edit_file 的判定规则：不唯一必须拒绝（这是它跟"盲写"的区别）、replace_all 全替换、
 * 找不到要回到 NotFound —— 这些规则直接决定会不会把用户文件改错，用单测锁死。
 */
class EditSupportTest {

    @Test
    fun uniqueMatchIsReplaced() {
        val plan = EditSupport.plan(
            content = "line one\nold value\nline three\n",
            oldString = "old value",
            newString = "new value",
            replaceAll = false,
        )
        assertTrue(plan is EditSupport.Plan.Replace)
        val replaced = plan as EditSupport.Plan.Replace
        assertEquals(1, replaced.occurrences)
        assertEquals("line one\nnew value\nline three\n", replaced.newContent)
    }

    @Test
    fun missingOldStringIsNotFound() {
        val plan = EditSupport.plan("abc", "xyz", "n", replaceAll = false)
        assertTrue(plan is EditSupport.Plan.NotFound)
        assertEquals(0, (plan as EditSupport.Plan.NotFound).occurrences)
    }

    @Test
    fun ambiguousMatchIsRejectedWithoutReplaceAll() {
        val plan = EditSupport.plan(
            content = "todo\ntodo\n",
            oldString = "todo",
            newString = "done",
            replaceAll = false,
        )
        assertTrue("出现两次时必须拒绝而不是替换第一个", plan is EditSupport.Plan.NotUnique)
        assertEquals(2, (plan as EditSupport.Plan.NotUnique).occurrences)
    }

    @Test
    fun replaceAllReplacesEveryOccurrence() {
        val plan = EditSupport.plan(
            content = "todo\ntodo\ntodo\n",
            oldString = "todo",
            newString = "done",
            replaceAll = true,
        )
        val replaced = plan as EditSupport.Plan.Replace
        assertEquals(3, replaced.occurrences)
        assertEquals("done\ndone\ndone\n", replaced.newContent)
    }

    @Test
    fun emptyNewStringDeletesTheMatch() {
        val plan = EditSupport.plan(
            content = "keep\nremove me\nkeep\n",
            oldString = "remove me\n",
            newString = "",
            replaceAll = false,
        )
        assertEquals("keep\nkeep\n", (plan as EditSupport.Plan.Replace).newContent)
    }

    @Test
    fun countOccurrencesIsNonOverlapping() {
        assertEquals(3, EditSupport.countOccurrences("ababab", "ab"))
        assertEquals(1, EditSupport.countOccurrences("aaaaa", "aaa"))
        assertEquals(0, EditSupport.countOccurrences("abc", ""))
    }

    @Test
    fun checkpointNamesDoNotOverwriteEachOther() {
        val dir = java.nio.file.Files.createTempDirectory("ckpt-test").toFile()
        try {
            val first = EditSupport.uniqueCheckpointFile(dir, "config.txt")
            assertEquals("config.txt", first.name)
            first.writeText("v1")
            val second = EditSupport.uniqueCheckpointFile(dir, "config.txt")
            assertEquals("config.txt.1", second.name)
            second.writeText("v2")
            val third = EditSupport.uniqueCheckpointFile(dir, "config.txt")
            assertEquals("config.txt.2", third.name)
        } finally {
            dir.deleteRecursively()
        }
    }
}
