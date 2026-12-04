package com.mobileagent.checkpoint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RunCheckpointTest {

    private fun entry(path: String, existed: Boolean = true) =
        CheckpointEntry(path = path, backupPath = if (existed) "$path.bak" else null, existedBefore = existed)

    @Test
    fun rollbackOrderIsReversed() {
        val entries = listOf(entry("/a"), entry("/b"), entry("/c"))
        assertEquals(
            listOf("/c", "/b", "/a"),
            RunCheckpointStore.rollbackOrder(entries).map { it.path },
        )
    }

    @Test
    fun samePathRecordedOnlyOnce() {
        val entries = listOf(entry("/a"))
        assertFalse(RunCheckpointStore.shouldRecord(entries, "/a"))
        assertTrue(RunCheckpointStore.shouldRecord(entries, "/b"))
    }

    @Test
    fun entriesCappedAtLimit() {
        val full = (0 until RunCheckpointStore.MAX_ENTRIES).map { entry("/file$it") }
        assertFalse(RunCheckpointStore.shouldRecord(full, "/new"))
    }

    @Test
    fun fileRollbackResultDescribeCoversAllCases() {
        val ok = RunCheckpointStore.FileRollbackResult(restored = 2, deleted = 1, failed = emptyList())
        assertTrue(ok.ok)
        assertTrue(ok.describe().contains("恢复 2"))
        assertTrue(ok.describe().contains("删除 1"))

        val failed = RunCheckpointStore.FileRollbackResult(
            restored = 0,
            deleted = 0,
            failed = listOf("/x", "/y", "/z", "/w"),
        )
        assertFalse(failed.ok)
        assertTrue(failed.describe().contains("4 个失败"))
    }

    @Test
    fun manifestSurvivesJsonRoundTrip() {
        val manifest = RunManifest(
            runId = "run-1",
            conversationId = 7,
            startedAt = 123L,
            lastMessageIdBefore = 42,
            userText = "改一下这个文件",
            entries = listOf(entry("/sdcard/a.txt"), entry("/sdcard/new.txt", existed = false)),
        )
        val json = kotlinx.serialization.json.Json { encodeDefaults = true; prettyPrint = true }
        val text = json.encodeToString(RunManifest.serializer(), manifest)
        val decoded = json.decodeFromString(RunManifest.serializer(), text)
        assertEquals(manifest, decoded)
        assertEquals(2, decoded.entries.size)
        assertEquals(false, decoded.entries[1].existedBefore)
    }

    @Test
    fun findsPathInOlderRunWhenLatestRunDidNotTouchIt() {
        // 2026-10-27 真机 bug：apply_patch 后开了新一轮（只读），工具卡上的"回滚此文件"
        // 只看 latest manifest → 报"没有检查点"。应按时间倒序找到真正包含该路径的那一轮。
        val oldRun = RunManifest(
            runId = "run-old",
            conversationId = 7,
            startedAt = 100L,
            lastMessageIdBefore = 1,
            userText = "patch",
            entries = listOf(entry("/sdcard/a.txt")),
        )
        val newRun = RunManifest(
            runId = "run-new",
            conversationId = 7,
            startedAt = 200L,
            lastMessageIdBefore = 2,
            userText = "read only",
            entries = emptyList(),
        )
        val found = RunCheckpointStore.findEntryForPath(listOf(oldRun, newRun), "/sdcard/a.txt")
        assertEquals("run-old", found?.first?.runId)
        assertEquals("/sdcard/a.txt", found?.second?.path)
        // 更新的 run 也改过同一文件时，选更新的那次
        val newerSame = oldRun.copy(runId = "run-newer", startedAt = 300L)
        assertEquals(
            "run-newer",
            RunCheckpointStore.findEntryForPath(listOf(oldRun, newRun, newerSame), "/sdcard/a.txt")?.first?.runId,
        )
        // 不存在时返回 null
        assertEquals(null, RunCheckpointStore.findEntryForPath(listOf(oldRun, newRun), "/sdcard/missing.txt"))
    }
}
