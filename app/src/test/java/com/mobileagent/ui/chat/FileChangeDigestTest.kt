package com.mobileagent.ui.chat

import com.mobileagent.agent.ToolCard
import com.mobileagent.agent.ToolStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「本轮改了哪些文件」的解析逻辑。
 *
 * 背景：这些统计**本来就在工具输出里**（`ShellTools.writeWithDiff` / `ApplyPatchTool.formatOutput`），
 * 只是被折叠的工具调用组挡住了。这里锁住解析口径，避免将来改工具输出格式时摘要静默变空。
 */
class FileChangeDigestTest {

    private fun ok(name: String, args: String, output: String) =
        ToolCard(key = name + "-1", name = name, args = args, status = ToolStatus.OK, output = output, elapsedMs = 10L)

    @Test
    fun `new file shows as create with added lines`() {
        val card = ok(
            "write_file",
            """{"path":"/sdcard/proj/src/Main.kt","content":"a\nb\nc"}""",
            "已写入 /sdcard/proj/src/Main.kt（12 字节）\n新文件：+3 行",
        )
        val rows = FileChangeDigest.rows(listOf(card))
        assertEquals(1, rows.size)
        assertEquals(FileChangeAction.CREATE, rows[0].action)
        assertEquals(3, rows[0].added)
        assertEquals(0, rows[0].removed)
        assertEquals("/sdcard/proj/src/Main.kt", rows[0].path)
    }

    @Test
    fun `modified file parses added and removed`() {
        val card = ok(
            "write_file",
            """{"path":"/sdcard/a.txt","content":"x"}""",
            "已写入 /sdcard/a.txt（4 字节）\n改动：+7 行 / -2 行\n```diff\n@@ -1 +1 @@\n-x\n+x\n```",
        )
        val row = FileChangeDigest.rows(listOf(card)).single()
        assertEquals(FileChangeAction.MODIFY, row.action)
        assertEquals(7, row.added)
        assertEquals(2, row.removed)
        assertTrue("详情里要保留 diff 供展开", row.detail.contains("```diff"))
    }

    @Test
    fun `edit file uses args path (header text differs)`() {
        val card = ok(
            "edit_file",
            """{"path":"/sdcard/b.kt","find":"old","replace":"new"}""",
            "已编辑（替换 1 处）/sdcard/b.kt（20 字节）\n改动：+1 行 / -1 行",
        )
        val row = FileChangeDigest.rows(listOf(card)).single()
        assertEquals("/sdcard/b.kt", row.path)
        assertEquals(1, row.added)
        assertEquals(1, row.removed)
    }

    @Test
    fun `apply patch yields one row per file with kind`() {
        val card = ok(
            "apply_patch",
            """{"patch":"--- a\n+++ b"}""",
            "已应用 3 个文件：\nA /p/new.kt (+5 -0)\nM /p/old.kt (+2 -3)\nD /p/gone.kt (+0 -9)\n\n```diff\n@@\n```",
        )
        val rows = FileChangeDigest.rows(listOf(card))
        assertEquals(3, rows.size)
        assertEquals(FileChangeAction.CREATE, rows[0].action)
        assertEquals("/p/new.kt", rows[0].path)
        assertEquals(FileChangeAction.MODIFY, rows[1].action)
        assertEquals(FileChangeAction.DELETE, rows[2].action)
        assertEquals(9, rows[2].removed)
    }

    @Test
    fun `apply patch dry run still lists files`() {
        val card = ok(
            "apply_patch",
            "{}",
            "dry_run：以下 1 个文件将被修改（未写盘；传 dry_run=false 才会真正应用）：\nM /p/a.kt (+1 -1)",
        )
        val rows = FileChangeDigest.rows(listOf(card))
        assertEquals(1, rows.size)
        assertEquals("/p/a.kt", rows[0].path)
    }

    @Test
    fun `apply draft falls back to target_path args`() {
        val card = ok(
            "apply_draft",
            """{"files":[{"staged_path":"/tmp/d/a.kt","target_path":"/sdcard/p/a.kt","overwrite":true}]}""",
            "已应用 1 个草稿文件：\n  /sdcard/p/a.kt（120 字节）\n（已记录回滚清单，可回滚）",
        )
        val rows = FileChangeDigest.rows(listOf(card))
        assertEquals(1, rows.size)
        assertEquals("/sdcard/p/a.kt", rows[0].path)
        assertEquals(FileChangeAction.UNKNOWN, rows[0].action)
    }

    @Test
    fun `failed and running writes are ignored`() {
        val failed = ToolCard("k", "write_file", """{"path":"/a"}""", ToolStatus.FAILED, "写入失败", 1L)
        val running = ToolCard("k2", "write_file", """{"path":"/b"}""", ToolStatus.RUNNING, null, null)
        assertTrue(FileChangeDigest.rows(listOf(failed, running)).isEmpty())
    }

    @Test
    fun `read only tools are ignored`() {
        val read = ok("read_file", """{"path":"/a"}""", "1: hello")
        assertTrue(FileChangeDigest.rows(listOf(read)).isEmpty())
    }

    @Test
    fun `same path written twice merges into one row with count`() {
        val first = ok("write_file", """{"path":"/p/a.kt"}""", "已写入 /p/a.kt\n改动：+1 行 / -1 行")
        val second = ok("write_file", """{"path":"/p/a.kt"}""", "已写入 /p/a.kt\n改动：+4 行 / -2 行")
        val rows = FileChangeDigest.rows(listOf(first, second))
        assertEquals("同一文件只占一行", 1, rows.size)
        assertEquals(2, rows[0].times)
        assertEquals("行数取最后一次", 4, rows[0].added)
        assertEquals(2, rows[0].removed)
    }

    @Test
    fun `summary mentions file count and line stats`() {
        val a = ok("write_file", """{"path":"/p/a.kt"}""", "已写入 /p/a.kt\n新文件：+10 行")
        val b = ok("write_file", """{"path":"/p/b.kt"}""", "已写入 /p/b.kt\n改动：+2 行 / -3 行")
        val summary = FileChangeDigest.summary(FileChangeDigest.rows(listOf(a, b)))
        assertTrue(summary, summary.contains("2 个文件"))
        assertTrue(summary, summary.contains("+12"))
        assertTrue(summary, summary.contains("−3"))
        assertTrue(summary, summary.contains("新建 1"))
    }

    @Test
    fun `short name keeps tail segments for narrow screen`() {
        // 窄屏只留最后两段（目录 + 文件名），完整路径在展开详情里给
        assertEquals(
            "main/AgentLoop.kt",
            FileChangeDigest.shortName("/sdcard/ma/app/src/main/AgentLoop.kt"),
        )
        assertEquals("a.kt", FileChangeDigest.shortName("a.kt"))
        assertEquals("", FileChangeDigest.summary(emptyList()))
    }

    @Test
    fun `diff lines extraction strips fences`() {
        val out = "已写入 /a（1 字节）\n改动：+1 行 / -0 行\n```diff\n@@ -1 +1 @@\n-x\n+x\n```"
        assertEquals(listOf("@@ -1 +1 @@", "-x", "+x"), diffLinesOf(out))
        assertTrue(diffLinesOf("已写入 /a").isEmpty())
    }

    @Test
    fun `malformed args never crash`() {
        val bad = ok("write_file", "{not json", "已写入 /a\n改动：+1 行 / -1 行")
        assertTrue(FileChangeDigest.rows(listOf(bad)).isEmpty())
        assertEquals(null, FileChangeDigest.argPath("{not json"))
    }
}
