package com.mobileagent.tools.patch

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * apply_patch 的纯逻辑单测：
 * - 多文件解析/应用、新增、删除；
 * - 逐 hunk 校验失败时的**原子性**（一个字节都不写）；
 * - dry_run 不写盘；路径越界拒绝；`\ No newline at end of file` 处理。
 *
 * 这些规则直接决定"会不会把用户仓库改坏"，必须由单测锁住。
 */
class PatchParserTest {

    private val tempDirs = ArrayList<File>()

    private fun newDir(): File = Files.createTempDirectory("patch-test-").toFile().also { tempDirs.add(it) }

    private fun writeFile(file: File, content: String) {
        file.parentFile?.mkdirs()
        file.writeText(content)
    }

    @After
    fun cleanup() {
        tempDirs.forEach { runCatching { it.deleteRecursively() } }
    }

    /** A.kt 共 11 行：hunk1 改第 2 行，hunk2 在第 10 行后插入一行。 */
    private fun baseA(): String = buildString {
        appendLine("class A {")
        appendLine("    val x = 1")
        appendLine("}")
        (4..9).forEach { appendLine("// filler $it") }
        appendLine("line ten")
        appendLine("line eleven")
    }

    private fun multiFilePatch(): String = """
        diff --git a/app/src/A.kt b/app/src/A.kt
        --- a/app/src/A.kt
        +++ b/app/src/A.kt
        @@ -1,3 +1,3 @@
         class A {
        -    val x = 1
        +    val x = 2
         }
        @@ -10,2 +10,3 @@
         line ten
        +line ten-b
         line eleven
        diff --git a/notes/new.txt b/notes/new.txt
        new file mode 100644
        --- /dev/null
        +++ b/notes/new.txt
        @@ -0,0 +1,2 @@
        +hello
        +world
        diff --git a/old.txt b/old.txt
        deleted file mode 100644
        --- a/old.txt
        +++ /dev/null
        @@ -1,2 +0,0 @@
        -gone1
        -gone2
    """.trimIndent()

    // ------------------------------------------------------------ 解析

    @Test
    fun parsesMultiFilePatch() {
        val patches = PatchParser.parse(multiFilePatch())
        assertEquals(3, patches.size)

        assertEquals(PatchParser.Kind.MODIFY, patches[0].kind)
        assertEquals("app/src/A.kt", patches[0].path)
        assertEquals(2, patches[0].hunks.size)
        assertEquals(2, patches[0].added)
        assertEquals(1, patches[0].removed)
        assertEquals(1, patches[0].hunks[0].oldStart)
        assertEquals(3, patches[0].hunks[0].oldCount)
        assertEquals(10, patches[0].hunks[1].oldStart)

        assertEquals(PatchParser.Kind.ADD, patches[1].kind)
        assertEquals("notes/new.txt", patches[1].path)
        assertNull(patches[1].oldPath)
        assertEquals(2, patches[1].added)
        assertEquals(0, patches[1].removed)

        assertEquals(PatchParser.Kind.DELETE, patches[2].kind)
        assertEquals("old.txt", patches[2].path)
        assertNull(patches[2].newPath)
        assertEquals(0, patches[2].added)
        assertEquals(2, patches[2].removed)
    }

    @Test
    fun plainDiffWithoutGitHeadersParses() {
        val patch = "--- a/x.txt\n+++ b/x.txt\n@@ -1 +1 @@\n-old\n+new\n"
        val patches = PatchParser.parse(patch)
        assertEquals(1, patches.size)
        assertEquals(PatchParser.Kind.MODIFY, patches[0].kind)
        assertEquals("x.txt", patches[0].path)
    }

    @Test
    fun hunkCountMismatchIsTolerated() {
        // 2026-10-30 用户实测：模型补丁的 @@ 计数经常写错（两次真机失败）。
        // 新语义：计数只作提示，以实际 body 为准，不再让整份补丁失败；
        // 应用阶段仍逐行校验上下文，写错会报"上下文不匹配"而不是乱改文件。
        val bad = "--- a/x.txt\n+++ b/x.txt\n@@ -1,3 +1,3 @@\n a\n-b\n+b2\n"
        val parsed = PatchParser.parseSafely(bad)
        assertNull("计数写错不应整份失败：${parsed.error}", parsed.error)
        assertEquals(1, parsed.patches.size)
        val hunk = parsed.patches[0].hunks.single()
        assertEquals(2, hunk.oldCount)
        assertEquals(2, hunk.newCount)
    }

    @Test
    fun bareHunkHeaderIsTolerated() {
        // 模型有时只写一个裸 "@@"（真机日志撞到过）——按"从头扫描 body"处理。
        val patch = "--- a/x.txt\n+++ b/x.txt\n@@\n a\n-b\n+b2\n"
        val parsed = PatchParser.parseSafely(patch)
        assertNull("裸 @@ 不应整份失败：${parsed.error}", parsed.error)
        assertEquals(1, parsed.patches.size)
        assertEquals(1, parsed.patches[0].hunks.size)
    }

    @Test
    fun garbageInputIsReportedNotCrashed() {
        val parsed = PatchParser.parseSafely("这不是补丁\n随便一段话")
        assertNotNull(parsed.error)
        assertTrue(parsed.patches.isEmpty())
        assertNotNull(PatchParser.parseSafely("").error)
    }

    @Test
    fun splitLinesKeepsTrailingNewlineFlag() {
        assertTrue(PatchParser.splitLines("").first.isEmpty())
        assertEquals(listOf("a", "b"), PatchParser.splitLines("a\nb\n").first)
        assertTrue(PatchParser.splitLines("a\nb\n").second)
        assertEquals(listOf("a", "b"), PatchParser.splitLines("a\nb").first)
        assertFalse(PatchParser.splitLines("a\nb").second)
    }

    // ------------------------------------------------------------ 应用

    @Test
    fun appliesMultiFilePatchInOneGo() {
        val dir = newDir()
        writeFile(File(dir, "app/src/A.kt"), baseA())
        writeFile(File(dir, "old.txt"), "gone1\ngone2\n")

        val result = PatchParser.applyTo(dir, PatchParser.parse(multiFilePatch()))

        assertTrue(result.error, result.ok)
        assertFalse(result.dryRun)
        assertEquals(3, result.files.size)
        assertEquals(PatchParser.Kind.ADD, result.files[1].kind)

        val a = File(dir, "app/src/A.kt").readText()
        assertTrue(a.contains("    val x = 2"))
        assertFalse(a.contains("    val x = 1"))
        assertTrue(a.contains("line ten\nline ten-b\nline eleven"))

        assertEquals("hello\nworld\n", File(dir, "notes/new.txt").readText())
        assertFalse(File(dir, "old.txt").exists())

        assertTrue(result.diff.contains("--- a/app/src/A.kt"))
        assertTrue(result.diff.contains("+++ /dev/null"))
        assertTrue(result.diff.contains("@@ -1,3 +1,3 @@"))
    }

    @Test
    fun dryRunWritesNothing() {
        val dir = newDir()
        val original = baseA()
        writeFile(File(dir, "app/src/A.kt"), original)
        writeFile(File(dir, "old.txt"), "gone1\ngone2\n")

        val result = PatchParser.applyTo(dir, PatchParser.parse(multiFilePatch()), dryRun = true)

        assertTrue(result.error, result.ok)
        assertTrue(result.dryRun)
        assertEquals(3, result.files.size)
        assertEquals(original, File(dir, "app/src/A.kt").readText())
        assertFalse(File(dir, "notes/new.txt").exists())
        assertTrue(File(dir, "old.txt").isFile)
        assertTrue(result.diff.isNotBlank())
    }

    @Test
    fun contextMismatchFailsWithoutWritingAnything() {
        val dir = newDir()
        val firstOriginal = "one\ntwo\nthree\n"
        writeFile(File(dir, "first.txt"), firstOriginal)
        writeFile(File(dir, "second.txt"), "actual second line\n")
        val patch = """
            --- a/first.txt
            +++ b/first.txt
            @@ -1,3 +1,3 @@
             one
            -two
            +TWO
             three
            --- a/second.txt
            +++ b/second.txt
            @@ -1,2 +1,2 @@
             expected line
            -old
            +new
        """.trimIndent()

        val result = PatchParser.applyTo(dir, PatchParser.parse(patch))

        assertFalse(result.ok)
        assertTrue(result.error!!.contains("second.txt"))
        assertTrue(result.error!!.contains("期望"))
        assertTrue(result.error!!.contains("实际"))
        // 原子性：第一个文件虽然补丁是合法的，也绝不能被写
        assertEquals(firstOriginal, File(dir, "first.txt").readText())
        assertEquals("actual second line\n", File(dir, "second.txt").readText())
    }

    @Test
    fun addingAnExistingFileIsRejected() {
        val dir = newDir()
        writeFile(File(dir, "new.txt"), "already here\n")
        val patch = "--- /dev/null\n+++ b/new.txt\n@@ -0,0 +1 @@\n+x\n"

        val result = PatchParser.applyTo(dir, PatchParser.parse(patch))

        assertFalse(result.ok)
        assertTrue(result.error!!.contains("新增文件已存在"))
        assertEquals("already here\n", File(dir, "new.txt").readText())
    }

    @Test
    fun deletingAMissingFileIsRejected() {
        val dir = newDir()
        val patch = "--- a/missing.txt\n+++ /dev/null\n@@ -1 +0,0 @@\n-x\n"

        val result = PatchParser.applyTo(dir, PatchParser.parse(patch))

        assertFalse(result.ok)
        assertTrue(result.error!!.contains("不存在"))
    }

    @Test
    fun noNewlineAtEndOfFileIsPreserved() {
        val dir = newDir()
        writeFile(File(dir, "x.txt"), "a\nb")
        val patch = "--- a/x.txt\n+++ b/x.txt\n@@ -1,2 +1,2 @@\n a\n-b\n" +
            "\\ No newline at end of file\n+b2\n\\ No newline at end of file\n"

        val parsed = PatchParser.parse(patch)
        assertTrue(parsed[0].hunks[0].noNewlineAtEnd)
        assertTrue(PatchParser.renderDiff(parsed).contains("\\ No newline at end of file"))

        val result = PatchParser.applyTo(dir, parsed)
        assertTrue(result.error, result.ok)
        assertEquals("a\nb2", File(dir, "x.txt").readText())
    }

    // ------------------------------------------------------------ 路径安全

    @Test
    fun pathTraversalIsRejected() {
        val dir = newDir()
        val escapedName = "escaped-${System.nanoTime()}.txt"
        val escaped = File(dir.parentFile, escapedName)
        val patch = "--- a/../$escapedName\n+++ b/../$escapedName\n@@ -0,0 +1 @@\n+hacked\n"

        val patches = PatchParser.parse(patch)
        assertEquals("../$escapedName", patches[0].path)

        val result = PatchParser.applyTo(dir, patches)

        assertFalse(result.ok)
        assertTrue(result.error!!.contains("越界"))
        assertFalse(escaped.exists())
    }

    @Test
    fun resolveTargetKeepsPathsInsideBase() {
        val dir = newDir()
        assertNotNull(PatchParser.resolveTarget(dir, "a/b.txt"))
        assertNotNull(PatchParser.resolveTarget(dir, "./a/./b.txt"))
        assertNull(PatchParser.resolveTarget(dir, "../evil.txt"))
        assertNull(PatchParser.resolveTarget(dir, "a/../../evil.txt"))
        assertNull(PatchParser.resolveTarget(dir, "/etc/passwd"))
        assertNull(PatchParser.resolveTarget(dir, ""))
    }

    @Test
    fun baseDirMustStayInsideWorkspaceWhenRelative() {
        val root = newDir()
        assertNull(PatchParser.resolveBase(root, null).error)
        assertNull(PatchParser.resolveBase(root, "sub/dir").error)
        val escaped = PatchParser.resolveBase(root, "../outside")
        assertNotNull(escaped.error)
        assertTrue(escaped.error!!.contains("越界"))
        // 绝对路径按字面使用（补丁文件仍受 resolveTarget 约束）
        assertNull(PatchParser.resolveBase(root, root.absolutePath).error)
    }

    @Test
    fun absoluteBaseDirAppliesUnderThatDir() {
        val root = newDir()
        val actual = File(root, "real").also { it.mkdirs() }
        writeFile(File(actual, "x.txt"), "old\n")
        val patches = PatchParser.parse(
            "--- a/x.txt\n+++ b/x.txt\n@@ -1 +1 @@\n-old\n+new\n",
        )

        val result = PatchParser.applyTo(actual, patches)

        assertTrue(result.error, result.ok)
        assertEquals("new\n", File(actual, "x.txt").readText())
        assertFalse(File(root, "x.txt").exists())
    }

    @Test
    fun appliesLfPatchToCrlfFileAndKeepsCrlf() {
        // 2026-10-27 真机回归：Windows 同步的 CRLF 文件不能让 LF 补丁全部失配。
        val root = newDir()
        writeFile(File(root, "Main.kt"), "fun main() {\r\n    println(\"hi\")\r\n}\r\n")
        val patches = PatchParser.parse(
            "--- a/Main.kt\n+++ b/Main.kt\n@@ -1,3 +1,4 @@\n fun main() {\n     println(\"hi\")\n }\n+// patched\n",
        )

        val result = PatchParser.applyTo(root, patches)

        assertTrue(result.error, result.ok)
        assertEquals(
            "fun main() {\r\n    println(\"hi\")\r\n}\r\n// patched\r\n",
            File(root, "Main.kt").readText(),
        )
    }
}
