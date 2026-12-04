package com.mobileagent.tools.git

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * git 工具组的纯逻辑单测：命令构造（安全引号 + cd）、宿主→guest 路径映射、
 * porcelain/status/log/diff 解析、输出截断、失败归因。
 *
 * 这些规则决定"命令会不会跑错目录 / 把引号拼坏 / 把 git 缺失误报成别的问题"。
 */
class GitCommandTest {

    // ------------------------------------------------------------ 路径映射

    @Test
    fun mapsHostStorageToGuestSdcard() {
        assertEquals("/sdcard", GitCommand.toGuestPath("/storage/emulated/0"))
        assertEquals("/sdcard/proj/src/a.kt", GitCommand.toGuestPath("/storage/emulated/0/proj/src/a.kt"))
        assertEquals("/sdcard/x", GitCommand.toGuestPath("/storage/self/primary/x"))
        assertEquals("/sdcard/proj", GitCommand.toGuestPath("/sdcard/proj"))
    }

    @Test
    fun mapsAppFilesToKaiAndKeepsVisibleGuestPaths() {
        assertEquals(
            "/kai/work/a.txt",
            GitCommand.toGuestPath("/data/user/0/com.KAI.ai/files/work/a.txt"),
        )
        assertEquals("/data/local/tmp/x", GitCommand.toGuestPath("/data/local/tmp/x"))
        assertEquals("/root/proj", GitCommand.toGuestPath("/root/proj"))
    }

    @Test
    fun rejectsUnmappableOrRelativePaths() {
        assertNull(GitCommand.toGuestPath(null))
        assertNull(GitCommand.toGuestPath(""))
        assertNull(GitCommand.toGuestPath("   "))
        assertNull(GitCommand.toGuestPath("proj/src"))
        assertNull(GitCommand.toGuestPath("/storage/emulated/1/x"))
        assertNull(GitCommand.toGuestPath("/data/data/com.other/files"))
    }

    @Test
    fun relativeToStripsRepoPrefixOnly() {
        assertEquals("src/a.kt", GitCommand.relativeTo("/sdcard/proj", "/sdcard/proj/src/a.kt"))
        assertEquals(".", GitCommand.relativeTo("/sdcard/proj/", "/sdcard/proj"))
        assertEquals("/sdcard/other/x", GitCommand.relativeTo("/sdcard/proj", "/sdcard/other/x"))
    }

    // ------------------------------------------------------------ 引号 / 命令构造

    @Test
    fun shellQuoteEscapesSingleQuotes() {
        assertEquals("'plain'", GitCommand.shQuote("plain"))
        assertEquals("'it'\\''s'", GitCommand.shQuote("it's"))
        assertEquals("'a b'", GitCommand.shQuote("a b"))
    }

    @Test
    fun statusCommandCdsIntoMappedDir() {
        assertEquals(
            "cd '/sdcard/proj' && git status --porcelain=v1 -b",
            GitCommand.statusCommand("/sdcard/proj"),
        )
        assertEquals("git status --porcelain=v1 -b", GitCommand.statusCommand(null))
        assertEquals("git status --porcelain=v1 -b", GitCommand.statusCommand("   "))
    }

    @Test
    fun diffCommandRespectsStagedPathAndQuoting() {
        assertEquals(
            "cd '/sdcard/proj' && git --no-pager diff --no-color",
            GitCommand.diffCommand("/sdcard/proj", staged = false, path = null),
        )
        assertTrue(GitCommand.diffCommand("/sdcard/proj", staged = true, path = null).contains("--cached"))
        val withPath = GitCommand.diffCommand("/sdcard/proj", staged = false, path = "src/a.kt")
        assertTrue(withPath.endsWith("-- 'src/a.kt'"))
        val quoted = GitCommand.diffCommand(null, staged = false, path = "it's.kt")
        assertTrue(quoted.contains("-- 'it'\\''s.kt'"))
        // 空白路径 = 不限定文件
        assertFalse(GitCommand.diffCommand(null, staged = false, path = "  ").contains(" -- "))
    }

    @Test
    fun logCommandUsesOneLineFormatAndClampsLimit() {
        assertEquals(
            "cd '/sdcard/p' && git --no-pager log -n 5 --date=short --pretty=format:'%h|%ad|%an|%s'",
            GitCommand.logCommand("/sdcard/p", 5),
        )
        assertTrue(GitCommand.logCommand(null, 0).contains("-n 10"))
        assertTrue(GitCommand.logCommand(null, -3).contains("-n 10"))
        assertTrue(GitCommand.logCommand(null, 999).contains("-n 50"))
        assertEquals(10, GitCommand.clampLimit(0))
        assertEquals(10, GitCommand.clampLimit(-1))
        assertEquals(50, GitCommand.clampLimit(51))
        assertEquals(7, GitCommand.clampLimit(7))
    }

    @Test
    fun commitCommandHandlesAllFilesAndPathSubset() {
        assertEquals(
            "git add -A && git commit -m 'init'",
            GitCommand.commitCommand(null, "init", emptyList()),
        )
        val subset = GitCommand.commitCommand("/sdcard/p", "fix: it's done", listOf("a.txt", " b.kt "))
        assertTrue(subset.startsWith("cd '/sdcard/p' && git add -- 'a.txt' 'b.kt'"))
        assertTrue(subset.contains("git commit -m 'fix: it'\\''s done' -- 'a.txt' 'b.kt'"))
        // 空/空白 paths = 等价于不指定路径
        assertEquals(
            "git add -A && git commit -m 'm'",
            GitCommand.commitCommand(null, "m", listOf("", "   ")),
        )
    }

    @Test
    fun branchCommandsAndValidation() {
        assertEquals("list", GitCommand.branchAction(null))
        assertEquals("list", GitCommand.branchAction("LIST"))
        assertEquals("create", GitCommand.branchAction("Create"))
        assertEquals("switch", GitCommand.branchAction("switch"))
        assertNull(GitCommand.branchAction("delete"))

        assertEquals("cd '/sdcard/p' && git branch -vv", GitCommand.branchCommand("/sdcard/p", "list", null))
        assertEquals(
            "cd '/sdcard/p' && git checkout -b 'feature/x'",
            GitCommand.branchCommand("/sdcard/p", "create", "feature/x"),
        )
        assertEquals(
            "cd '/sdcard/p' && git checkout 'main'",
            GitCommand.branchCommand("/sdcard/p", "switch", "main"),
        )

        assertNull(GitCommand.validateBranchName("feature/login"))
        assertNull(GitCommand.validateBranchName("main"))
        assertTrue(GitCommand.validateBranchName(null)!!.contains("缺少 name"))
        assertTrue(GitCommand.validateBranchName("")!!.contains("缺少 name"))
        assertTrue(GitCommand.validateBranchName("-D")!!.contains("不能以 -"))
        assertTrue(GitCommand.validateBranchName("a b")!!.contains("空白"))
        assertTrue(GitCommand.validateBranchName("a..b")!!.contains("不允许的字符"))
    }

    // ------------------------------------------------------------ 解析

    @Test
    fun parsesPorcelainStatusWithUpstream() {
        val raw = """
            ## main...origin/main [ahead 1, behind 2]
             M src/a.kt
            ?? new file.txt
            R  old.txt -> new.txt
            A  added.kt
        """.trimIndent()
        val summary = GitCommand.parseStatus(raw)

        assertEquals("main", summary.branch)
        assertEquals("origin/main", summary.upstream)
        assertEquals(1, summary.ahead)
        assertEquals(2, summary.behind)
        assertFalse(summary.detached)
        assertFalse(summary.noCommitsYet)
        assertEquals(4, summary.changes.size)
        assertEquals(' ', summary.changes[0].x)
        assertEquals('M', summary.changes[0].y)
        assertEquals("src/a.kt", summary.changes[0].path)
        assertTrue(summary.changes[1].isUntracked)
        assertEquals("new file.txt", summary.changes[1].path)
        assertEquals("old.txt", summary.changes[2].originalPath)
        assertEquals("new.txt", summary.changes[2].path)
        assertEquals("R ", summary.changes[2].label)
    }

    @Test
    fun parsesBranchWithoutUpstreamDetachedAndUnborn() {
        val plain = GitCommand.parseStatus("## main\n")
        assertEquals("main", plain.branch)
        assertNull(plain.upstream)
        assertEquals(0, plain.ahead)

        val detached = GitCommand.parseStatus("## HEAD (no branch)\n")
        assertTrue(detached.detached)

        val unborn = GitCommand.parseStatus("## No commits yet on main\n")
        assertTrue(unborn.noCommitsYet)
        assertEquals("main", unborn.branch)
    }

    @Test
    fun parsesOneLineLog() {
        val raw = "abc123|2026-10-27|Kai|feat: add x\n" +
            "def456|2026-10-26|Kai|fix: a|b\n" +
            "\n"
        val entries = GitCommand.parseLog(raw)
        assertEquals(2, entries.size)
        assertEquals("abc123", entries[0].hash)
        assertEquals("2026-10-27", entries[0].date)
        assertEquals("Kai", entries[0].author)
        assertEquals("feat: add x", entries[0].subject)
        assertEquals("fix: a|b", entries[1].subject)
    }

    @Test
    fun summarizesDiffWithoutCountingFileHeaders() {
        val diff = """
            diff --git a/a.txt b/a.txt
            index 0000000..1111111 100644
            --- a/a.txt
            +++ b/a.txt
            @@ -1,2 +1,2 @@
            -old
            +new
             keep
        """.trimIndent()
        val stat = GitCommand.summarizeDiff(diff)
        assertEquals(1, stat.files)
        assertEquals(1, stat.added)
        assertEquals(1, stat.removed)
    }

    @Test
    fun capsLongOutput() {
        assertEquals("abc", GitCommand.cap("abc"))
        val long = "x".repeat(30_000)
        val capped = GitCommand.cap(long, 100)
        assertTrue(capped.length < long.length)
        assertTrue(capped.contains("已截断"))
        val defaultCapped = GitCommand.cap(long)
        assertTrue(defaultCapped.contains("已截断"))
        assertTrue(defaultCapped.length < long.length)
    }

    // ------------------------------------------------------------ 失败归因

    @Test
    fun recognizesGitMissing() {
        assertTrue(GitCommand.isGitMissing(127, ""))
        assertTrue(GitCommand.isGitMissing(1, "bash: git: command not found"))
        assertTrue(GitCommand.isGitMissing(1, "git: not found"))
        assertFalse(GitCommand.isGitMissing(1, "fatal: unable to read tree"))
    }

    @Test
    fun recognizesOtherFailureModes() {
        assertTrue(GitCommand.isNotGitRepo("fatal: not a git repository (or any of the parent directories): .git"))
        assertFalse(GitCommand.isNotGitRepo("fatal: unable to read tree"))
        assertTrue(GitCommand.isIdentityMissing("*** Please tell me who you are."))
        assertTrue(GitCommand.isIdentityMissing("fatal: unable to auto-detect email address"))
        assertTrue(GitCommand.isNothingToCommit("nothing to commit, working tree clean"))
        assertTrue(GitCommand.isNoCommitsYet("fatal: your current branch 'main' does not have any commits yet"))
        assertFalse(GitCommand.isNoCommitsYet("fatal: not a git repository"))
        assertTrue(GitCommand.isNoUpstream("fatal: The current branch x has no upstream branch"))
        assertTrue(
            GitCommand.isLinuxMissing(-1, "内置 Linux 环境未安装：请在「设置 → Linux 终端环境」下载"),
        )
        assertFalse(GitCommand.isLinuxMissing(0, ""))
    }
}
