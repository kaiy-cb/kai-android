package com.mobileagent.tools

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `apply_draft` 的纯逻辑测试：参数解析 + 草稿路径必须来自本会话暂存区。
 */
class ApplyDraftSpecTest {

    private fun obj(json: String): JsonObject = Json.parseToJsonElement(json) as JsonObject

    @Test
    fun parsesDraftEntriesWithOverwrite() {
        val parsed = ApplyDraftSpec.parse(
            obj(
                """
                {"files":[
                  {"staged_path":"/sdcard/KAI/sessions/1/subagent-drafts/2/task1/docs/a.md","target_path":"~/project/docs/a.md"},
                  {"staged_path":"/sdcard/KAI/sessions/1/subagent-drafts/2/task2/docs/b.md","target_path":"/sdcard/project/docs/b.md","overwrite":true}
                ]}
                """.trimIndent(),
            ),
        )
        assertNull(parsed.error)
        assertEquals(2, parsed.entries.size)
        assertFalse(parsed.entries[0].overwrite)
        assertTrue(parsed.entries[1].overwrite)
        assertEquals("/sdcard/project/docs/b.md", parsed.entries[1].targetPath)
    }

    @Test
    fun rejectsMissingFieldsAndRelativeStagedPaths() {
        assertTrue(ApplyDraftSpec.parse(obj("""{}""")).error != null)
        assertTrue(ApplyDraftSpec.parse(obj("""{"files":[]}""")).error != null)
        assertTrue(ApplyDraftSpec.parse(obj("""{"files":[{"staged_path":"/a"}]}""")).error != null)
        // staged 必须是绝对路径（来自报告里的草稿路径）
        assertTrue(
            ApplyDraftSpec.parse(
                obj("""{"files":[{"staged_path":"relative/a.md","target_path":"/b.md"}]}"""),
            ).error != null,
        )
        // target 必须是绝对路径或 ~/…（不能是裸相对路径）
        assertTrue(
            ApplyDraftSpec.parse(
                obj("""{"files":[{"staged_path":"/a.md","target_path":"docs/b.md"}]}"""),
            ).error != null,
        )
    }

    @Test
    fun draftMustBeInsideThisConversationsDraftRoot() {
        val root = File(System.getProperty("java.io.tmpdir"), "kai-apply-test-${System.nanoTime()}")
        val inside = File(root, "123/task1/docs/a.md")
        inside.parentFile?.mkdirs()
        inside.writeText("hello")
        assertTrue(ApplyDraftSpec.isInsideDraftsRoot(root, inside.absolutePath))

        // 同目录但不是草稿根的子目录 → 拒绝
        val sibling = File(root.parentFile, "not-drafts/a.md")
        assertFalse(ApplyDraftSpec.isInsideDraftsRoot(root, sibling.absolutePath))

        // 用 .. 试图越界 → canonical 后不在 root 下 → 拒绝
        assertFalse(
            ApplyDraftSpec.isInsideDraftsRoot(
                root,
                File(root, "123/../../outside.md").absolutePath,
            ),
        )
        runCatching { root.deleteRecursively() }
    }
}
