package com.mobileagent.agent.workspace

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WorkspaceChangeTrackerTest {

    private lateinit var root: File
    private var statusCalls = 0
    private var gitRepo = true

    @Before
    fun setUp() {
        root = Files.createTempDirectory("kai-ws").toFile()
        File(root, "src").mkdirs()
        File(root, "src/a.kt").writeText("a\nb\nc\n")
        File(root, "new.txt").writeText("l1\nl2\n")
        statusCalls = 0
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun out(code: Int, text: String) = WorkspaceCommandOutput(code, text)

    private fun fakeRunner(): WorkspaceCommandRunner = WorkspaceCommandRunner { _, command ->
        when {
            command == "git rev-parse --show-toplevel" ->
                if (gitRepo) out(0, root.absolutePath) else out(128, "")
            command.startsWith("git stash create") -> out(0, "abc123")
            command.startsWith("git status --porcelain") -> {
                // begin 第一次：无未跟踪；finish 第二次：本轮新增 new.txt
                val text = if (statusCalls++ == 0) "" else "?? new.txt\n"
                out(0, text)
            }
            command.startsWith("git diff --numstat") -> out(0, "2\t1\tsrc/a.kt\n")
            command.startsWith("git diff -U3") ->
                out(0, "@@ -1,3 +1,3 @@\n a\n-b\n+B\n c\n")
            else -> out(1, "")
        }
    }

    @Test
    fun `begin and finish produce workspace summary with new untracked files`() = runBlocking {
        val tracker = WorkspaceChangeTracker(fakeRunner())
        assertTrue(tracker.begin(1, root.absolutePath))

        val summary = tracker.finish(1)
        assertNotNull(summary)
        summary!!
        assertEquals(root.absolutePath, summary.cwd)
        assertEquals(2, summary.total)
        // new.txt（新增 2 行）+ src/a.kt（+2/-1）
        assertEquals(4L, summary.added)
        assertEquals(1L, summary.deleted)
        assertEquals(listOf("new.txt", "src/a.kt"), summary.files.map { it.path })
        assertEquals(2L, summary.files[0].added)
    }

    @Test
    fun `diffFile returns hunks for tracked files and insert hunk for new files`() = runBlocking {
        val tracker = WorkspaceChangeTracker(fakeRunner())
        assertTrue(tracker.begin(1, root.absolutePath))
        tracker.finish(1)

        val tracked = tracker.diffFile(1, 1)
        assertTrue(tracked is WorkspaceFileDiff.Text)
        tracked as WorkspaceFileDiff.Text
        assertEquals("src/a.kt", tracked.path)
        assertTrue(tracked.hunks.isNotEmpty())

        val newFile = tracker.diffFile(1, 0)
        assertTrue(newFile is WorkspaceFileDiff.Text)
    }

    @Test
    fun `non git workspace is unsupported without throwing`() = runBlocking {
        gitRepo = false
        val tracker = WorkspaceChangeTracker(fakeRunner())
        assertFalse(tracker.begin(2, root.absolutePath))
        assertNull(tracker.finish(2))
    }

    @Test
    fun `clear removes tracked state`() = runBlocking {
        val tracker = WorkspaceChangeTracker(fakeRunner())
        tracker.begin(3, root.absolutePath)
        tracker.clear(3)
        assertNull(tracker.finish(3))
    }

    @Test
    fun `non git fallback computes changes from checkpoint backups`() = runBlocking {
        gitRepo = false
        val backup = File(root, "hello.backup.txt").apply { writeText("a\nb\n") }
        val edited = File(root, "hello.txt").apply { writeText("a\nB\nc\n") }
        val created = File(root, "new.txt").apply { writeText("l1\nl2\n") }
        val source = WorkspaceCheckpointSource { _, _ ->
            listOf(
                CheckpointFileRef(edited.absolutePath, backup.absolutePath, existedBefore = true),
                CheckpointFileRef(created.absolutePath, null, existedBefore = false),
            )
        }
        val tracker = WorkspaceChangeTracker(fakeRunner(), source)
        assertTrue(tracker.begin(9, root.absolutePath))

        val summary = tracker.finish(9)
        assertNotNull(summary)
        summary!!
        assertEquals(2, summary.total)
        val editedFile = summary.files.first { it.path == edited.absolutePath }
        assertEquals(2L, editedFile.added)
        assertEquals(1L, editedFile.deleted)
        val createdFile = summary.files.first { it.path == created.absolutePath }
        assertEquals(2L, createdFile.added)
        assertEquals(0L, createdFile.deleted)

        val diff = tracker.diffFile(9, summary.files.indexOfFirst { it.path == edited.absolutePath })
        assertTrue(diff is WorkspaceFileDiff.Text)
        diff as WorkspaceFileDiff.Text
        assertTrue(diff.hunks.isNotEmpty())
        assertTrue(diff.hunks.flatMap { it.lines }.contains("-b"))
        assertTrue(diff.hunks.flatMap { it.lines }.contains("+B"))
    }

    @Test
    fun `fallback ignores unchanged files`() = runBlocking {
        gitRepo = false
        val backup = File(root, "same.backup.txt").apply { writeText("same\n") }
        val same = File(root, "same.txt").apply { writeText("same\n") }
        val source = WorkspaceCheckpointSource { _, _ ->
            listOf(CheckpointFileRef(same.absolutePath, backup.absolutePath, existedBefore = true))
        }
        val tracker = WorkspaceChangeTracker(fakeRunner(), source)
        assertTrue(tracker.begin(10, root.absolutePath))
        val summary = tracker.finish(10)
        assertNotNull(summary)
        assertEquals(0, summary!!.total)
        assertTrue(summary.files.isEmpty())
    }
}
