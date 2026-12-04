package com.mobileagent.data.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.mobileagent.data.db.MessageEntity
import com.mobileagent.data.remote.KaiAccountClient

/**
 * 云同步纯逻辑：rev 记录编解码、键位生成（MCP 的 ASCII 约束）、冲突副本命名与内容重建、
 * 内容归一化哈希（"本机生成"与"服务端回存"必须判等，否则每次同步都会误报冲突）。
 */
class CloudSyncRulesTest {

    // ---------- rev 记录 ----------

    @Test
    fun trackedCodecRoundTrips() {
        val m = mapOf(
            "skills/a/SKILL.md" to CloudSyncRules.Tracked(3, "hash-a"),
            "notes/咖啡.md" to CloudSyncRules.Tracked(1, "hash-b"),
        )
        val decoded = CloudSyncRules.decodeTracked(CloudSyncRules.encodeTracked(m))
        assertEquals(m, decoded)
    }

    @Test
    fun trackedCodecToleratesGarbage() {
        // "a\tb\tc" 的 rev 不是数字 → 整行跳过；只剩 x
        val decoded = CloudSyncRules.decodeTracked("garbage\nkey-only\na\tb\tc\nx\t5\th")
        assertEquals(1, decoded.size)
        assertTrue(decoded.containsKey("x"))
        assertEquals(5, decoded["x"]?.rev)
    }

    // ---------- 启动同步判定 ----------

    @Test
    fun launchSyncRequiresSwitchLoginAndIdle() {
        assertTrue(CloudSyncRules.shouldLaunchSync(anyEnabled = true, loggedIn = true, busy = false))
        assertFalse("开关全关不触发", CloudSyncRules.shouldLaunchSync(anyEnabled = false, loggedIn = true, busy = false))
        assertFalse("未登录不触发", CloudSyncRules.shouldLaunchSync(anyEnabled = true, loggedIn = false, busy = false))
        assertFalse("已在同步不重复触发", CloudSyncRules.shouldLaunchSync(anyEnabled = true, loggedIn = true, busy = true))
    }

    // ---------- 键位 ----------

    @Test
    fun skillKeyIsStableAndSafe() {
        assertEquals("skills/代码审查/SKILL.md", CloudSyncRules.skillKey("代码审查"))
        // 危险字符（含 /）被 safeName 抹平成 _
        assertEquals("skills/a_b_SKILL/SKILL.md", CloudSyncRules.skillKey("a/b SKILL"))
    }

    @Test
    fun mcpKeyIsAsciiOnly() {
        val key = CloudSyncRules.mcpKey("我的 服务器")
        assertTrue("必须满足服务端正则", CloudSyncRules.isSafeMcpKey(key))
        assertTrue("中文要被转写掉", key.none { it.code > 0x7e })
    }

    @Test
    fun safetyGuardsRejectTraversal() {
        assertFalse(CloudSyncRules.isSafeMcpKey("mcp/../etc/passwd"))
        assertFalse(CloudSyncRules.isSafeMcpKey("mcp/中文/server.json"))
        assertFalse(CloudSyncRules.isSafeMemoryKey("notes/../secret.md"))
        assertFalse(CloudSyncRules.isSafeMemoryKey("notes/sub/deep.md"))
        assertFalse(CloudSyncRules.isSafeMemoryKey("other/x.md"))
        assertFalse(CloudSyncRules.isSafeMemoryKey("notes/.hidden.md"))
        assertTrue(CloudSyncRules.isSafeMemoryKey("notes/正常笔记.md"))
        assertTrue(CloudSyncRules.isSafeMemoryKey("experience/preferences.md"))
    }

    // ---------- 冲突副本 ----------

    @Test
    fun skillConflictKeyAndContentRename() {
        val key = CloudSyncRules.skillKey("代码审查")
        val conflict = CloudSyncRules.conflictKey("skills", key, 0L)
        assertTrue(conflict!!.startsWith("skills/代码审查.conflict-"))
        assertTrue(conflict.endsWith("/SKILL.md"))

        val content = CloudSyncRules.buildConflictContent(
            "skills", key, conflict,
            """{"name":"代码审查","description":"d","content":"正文"}""",
        )!!
        val rebuilt = CloudSyncRules.canonicalHash("skills", content)
        val expectedName = conflict.removePrefix("skills/").removeSuffix("/SKILL.md")
        assertEquals(
            CloudSyncRules.canonicalHash("skills", """{"name":"$expectedName","description":"d","content":"正文"}"""),
            rebuilt,
        )
    }

    @Test
    fun conflictContentRejectsBrokenJson() {
        assertNull(CloudSyncRules.buildConflictContent("skills", "skills/a/SKILL.md", "skills/b/SKILL.md", "not-json"))
        // MCP 不做副本
        assertNull(CloudSyncRules.conflictKey("mcp", "mcp/demo/server.json", 0L))
        assertNull(CloudSyncRules.buildConflictContent("mcp", "mcp/demo/server.json", null, "{}"))
    }

    @Test
    fun memoryConflictKeyKeepsDirAndAddsSuffix() {
        val key = CloudSyncRules.conflictKey("notes", "notes/待办.md", 0L)
        assertTrue(key!!.startsWith("notes/待办.conflict-"))
        assertTrue(key.endsWith(".md"))
        assertTrue(CloudSyncRules.isSafeMemoryKey(key))
    }

    // ---------- 归一化哈希 ----------

    @Test
    fun canonicalHashIgnoresKeyOrderAndWhitespace() {
        val mine = """{"name":"a","description":"d","content":"c"}"""
        val fromServer = "{\n  \"content\" : \"c\",\n  \"name\": \"a\",\n  \"description\": \"d\"\n}"
        assertEquals(
            CloudSyncRules.canonicalHash("skills", mine),
            CloudSyncRules.canonicalHash("skills", fromServer),
        )
        assertNotEquals(
            CloudSyncRules.canonicalHash("skills", mine),
            CloudSyncRules.canonicalHash("skills", """{"name":"a","description":"d","content":"改了"}"""),
        )
    }

    @Test
    fun canonicalHashForMcpIgnoresHeaderOrder() {
        val a = """{"name":"s","url":"https://x","headers":{"B":"2","A":"1"},"enabled":true,"allowPrivate":false}"""
        val b = """{"allowPrivate":false,"enabled":true,"headers":{"A":"1","B":"2"},"url":"https://x","name":"s"}"""
        assertEquals(CloudSyncRules.canonicalHash("mcp", a), CloudSyncRules.canonicalHash("mcp", b))
    }

    // ---------- 内容包结构识别（用户自己压的 zip 不要求固定布局） ----------

    private fun tempDir(): java.io.File = java.io.File(
        System.getProperty("java.io.tmpdir"),
        "skilldirs_test_" + System.nanoTime(),
    ).apply { mkdirs() }

    private fun mkFile(root: java.io.File, rel: String) {
        val f = java.io.File(root, rel)
        f.parentFile?.mkdirs()
        f.writeText("x")
    }

    @Test
    fun findSkillDirsFlatLayout() {
        val root = tempDir()
        try {
            mkFile(root, "技能A/SKILL.md")
            mkFile(root, "技能B/SKILL.md")
            mkFile(root, "技能A/references/x.md")
            val dirs = ContentSyncRules.findSkillDirs(root).map { it.name }.sorted()
            assertEquals(listOf("技能A", "技能B"), dirs)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun findSkillDirsNestedOuterFolder() {
        // 用户把 "skills" 文件夹本身压进 zip：外面套了一层（甚至多层）也要能找到
        val root = tempDir()
        try {
            mkFile(root, "skills/技能A/SKILL.md")
            mkFile(root, "skills/技能B/SKILL.md")
            val dirs = ContentSyncRules.findSkillDirs(root).map { it.name }.sorted()
            assertEquals(listOf("技能A", "技能B"), dirs)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun findSkillDirsSkipsJunkAndRespectsCase() {
        val root = tempDir()
        try {
            mkFile(root, "__MACOSX/技能A/SKILL.md")
            mkFile(root, ".hidden/技能B/SKILL.md")
            mkFile(root, "技能C/skill.md") // 大小写变体也算技能
            val dirs = ContentSyncRules.findSkillDirs(root).map { it.name }
            assertEquals(listOf("技能C"), dirs)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun findSkillDirsEmptyWhenNoSkills() {
        val root = tempDir()
        try {
            mkFile(root, "readme.txt")
            mkFile(root, "docs/guide.md")
            assertTrue(ContentSyncRules.findSkillDirs(root).isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    // ---------- 对话同步的键位与决策 ----------

    @Test
    fun convKeysParse() {
        assertEquals(12L, CloudSyncRules.convIdFromMetaKey("conv_12"))
        assertNull("块键不是元数据键", CloudSyncRules.convIdFromMetaKey("conv_3_b1"))
        assertEquals(3L, CloudSyncRules.convIdFromBlockKey("conv_3_b1"))
        assertEquals(10, CloudSyncRules.convBlockSeq("conv_3_b10"))
        assertNull(CloudSyncRules.convIdFromBlockKey("weird"))
    }

    @Test
    fun convBlockSeqSortsNumerically() {
        // 字符串序会把 b10 排在 b2 前面——必须按数字排
        val sorted = listOf("conv_3_b10", "conv_3_b2", "conv_3_b1")
            .sortedBy { CloudSyncRules.convBlockSeq(it) }
        assertEquals(listOf("conv_3_b1", "conv_3_b2", "conv_3_b10"), sorted)
    }

    @Test
    fun convCountAndTitleParse() {
        assertEquals(53, CloudSyncRules.convCount("""{"title":"zm","count":53}"""))
        assertEquals(0, CloudSyncRules.convCount("not json"))
        assertEquals("zm", CloudSyncRules.convTitle("""{"title":"zm","count":53}"""))
        assertEquals("对话", CloudSyncRules.convTitle("""{"title":"  "}"""))
        assertEquals("对话", CloudSyncRules.convTitle("broken"))
    }

    @Test
    fun sameCountDoesNotProveConversationIdentity() {
        assertEquals(0L, CloudSyncRules.decideCloudId(7, 53, 53, keyTombstoned = false))
        assertEquals(7L, CloudSyncRules.decideCloudId(7, 53, 53, false, "same", "same"))
        assertEquals(0L, CloudSyncRules.decideCloudId(7, 53, 53, false, "local", "other"))
        // 条数不符 = 编号撞车（新装机 id 1 撞上云端旧 conv_1）→ 必须分配新 id，绝不覆盖
        assertEquals(0L, CloudSyncRules.decideCloudId(1, 0, 53, keyTombstoned = false))
        assertEquals(0L, CloudSyncRules.decideCloudId(1, 3, 53, keyTombstoned = false))
        // 云端没这个键 → 分配新 id
        assertEquals(0L, CloudSyncRules.decideCloudId(5, 10, null, keyTombstoned = false))
        // 刚打过墓碑（用户刚删的）→ 不认领
        assertEquals(0L, CloudSyncRules.decideCloudId(5, 10, 10, keyTombstoned = true))
        // 空会话永不认领/上传
        assertEquals(0L, CloudSyncRules.decideCloudId(5, 0, 0, keyTombstoned = false))
    }

    @Test
    fun conversationFingerprintIncludesEditsTitleAndToolMetadata() {
        val message = MessageEntity(conversationId = 1, role = "assistant", content = "answer", createdAt = 10)
        val hash = CloudSyncRules.conversationHash("title", listOf(message))
        assertNotEquals(hash, CloudSyncRules.conversationHash("renamed", listOf(message)))
        assertNotEquals(hash, CloudSyncRules.conversationHash("title", listOf(message.copy(content = "edited"))))
        assertNotEquals(hash, CloudSyncRules.conversationHash("title", listOf(message.copy(thinking = "reason"))))
        assertNotEquals(hash, CloudSyncRules.conversationHash("title", listOf(message.copy(toolCallId = "call-1"))))
        assertEquals(hash, CloudSyncRules.conversationHash("title", listOf(message.copy(id = 999, conversationId = 42))))
    }

    @Test
    fun restoreSelectsOnlyTheCommittedSnapshot() {
        val snapshot = "a".repeat(64)
        val other = "b".repeat(64)
        val committed = KaiAccountClient.SyncItem("conv_8_s${snapshot}_b1", 1, false, "{}")
        val staged = KaiAccountClient.SyncItem("conv_8_s${other}_b1", 1, false, "{}")
        val legacy = KaiAccountClient.SyncItem("conv_8_b1", 1, false, "{}")
        assertEquals(8L, CloudSyncRules.convIdFromBlockKey(committed.key))
        assertEquals(listOf(committed), CloudSyncRules.committedBlocks(
            """{"snapshot_id":"$snapshot","block_count":1,"count":1}""", listOf(staged, committed, legacy),
        ))
    }

    @Test(expected = IllegalStateException::class)
    fun incompleteSnapshotCannotBeRestored() {
        val snapshot = "a".repeat(64)
        CloudSyncRules.committedBlocks(
            """{"snapshot_id":"$snapshot","block_count":2,"count":51}""",
            listOf(KaiAccountClient.SyncItem("conv_8_s${snapshot}_b1", 1, false, "{}")),
        )
    }

    // ---------- Wave1-C：pull 增量水位（since）决策 ----------

    @Test
    fun sinceRequiresWatermarkAndFullBaseline() {
        val now = 1_000_000_000_000L
        // 没有水位 → 全量
        assertFalse(CloudSyncRules.shouldUseSince(null, now - 1000, now))
        assertFalse(CloudSyncRules.shouldUseSince("", now - 1000, now))
        assertFalse(CloudSyncRules.shouldUseSince("   ", now - 1000, now))
        // 有水位但从没成功全量过（lastFullAt=0）→ 全量
        assertFalse(CloudSyncRules.shouldUseSince("2026-10-25T10:00:00.000Z", 0L, now))
        // 有水位 + 24h 内做过全量 → 增量
        assertTrue(CloudSyncRules.shouldUseSince("2026-10-25T10:00:00.000Z", now - 60_000, now))
        // 刚做过全量 → 增量
        assertTrue(CloudSyncRules.shouldUseSince("2026-10-25T10:00:00.000Z", now, now))
    }

    @Test
    fun sinceFallsBackToFullAfterResyncWindowAndHandlesClockSkew() {
        val now = 1_000_000_000_000L
        val day = CloudSyncRules.FULL_RESYNC_MS
        val since = "2026-10-25T10:00:00.000Z"
        // 距上次全量超过 24h → 全量兜底（兜住墓碑被清理/服务端重建）
        assertFalse(CloudSyncRules.shouldUseSince(since, now - day - 1, now))
        // 刚好 24h 边界 → 仍可增量
        assertTrue(CloudSyncRules.shouldUseSince(since, now - day, now))
        // 时钟回拨（lastFullAt 在未来）→ 保守全量
        assertFalse(CloudSyncRules.shouldUseSince(since, now + 60_000, now))
        // 可配置窗口（单测/将来调参用）
        assertTrue(CloudSyncRules.shouldUseSince(since, now - 2_000, now, fullResyncMs = 5_000))
        assertFalse(CloudSyncRules.shouldUseSince(since, now - 6_000, now, fullResyncMs = 5_000))
    }

    // ---------- 0.1.69 P0 回归：增量拉下本地修改必须上行 ----------

    private fun trackedOf(kind: String, json: String) =
        CloudSyncRules.Tracked(1, CloudSyncRules.canonicalHash(kind, json))

    @Test
    fun incrementalPushIncludesLocallyEditedTrackedItems() {
        val cloudOld = """{"text":"旧内容"}"""
        val localNew = """{"text":"用户改过"}"""
        val local = mapOf("notes/a.md" to localNew, "notes/unchanged.md" to cloudOld)
        val tracked = mapOf(
            "notes/a.md" to trackedOf("notes", cloudOld),
            "notes/unchanged.md" to trackedOf("notes", cloudOld),
        )
        // 云端这一页没有这两条（增量拉只含云端变化）→ 只有本地改过的 a.md 需要上行
        assertEquals(
            listOf("notes/a.md"),
            CloudSyncRules.pendingIncrementalPushes("notes", local, tracked, emptySet()),
        )
    }

    @Test
    fun incrementalPushSkipsUnchangedAndNewItems() {
        val json = """{"text":"same"}"""
        val local = mapOf(
            "notes/synced.md" to json,          // 已同步且没改 → 不推
            "notes/new.md" to """{"text":"new"}""", // 新条目 → 由常规第 2 步处理，这里不重复
        )
        val tracked = mapOf("notes/synced.md" to trackedOf("notes", json))
        assertEquals(
            emptyList<String>(),
            CloudSyncRules.pendingIncrementalPushes("notes", local, tracked, emptySet()),
        )
    }

    @Test
    fun incrementalPushSkipsKeysAlreadyInCloudPage() {
        val cloudOld = """{"text":"old"}"""
        val localNew = """{"text":"edited"}"""
        val local = mapOf("notes/both.md" to localNew)
        val tracked = mapOf("notes/both.md" to trackedOf("notes", cloudOld))
        // key 出现在本页 = 云端也变了 → 必须走 page 里的冲突/合并分支，别在这里直接覆盖
        assertEquals(
            emptyList<String>(),
            CloudSyncRules.pendingIncrementalPushes("notes", local, tracked, setOf("notes/both.md")),
        )
    }

    @Test
    fun incrementalPushHandlesKindCanonicalHashAndSorts() {
        // skills 的 canonicalHash 只看 name/description/content；同内容不同键序应判"没改"
        val a = """{"name":"s","description":"d","content":"c1"}"""
        val b = """{"content":"c1","name":"s","description":"d"}"""
        val local = mapOf(
            "skills/z/SKILL.md" to """{"name":"z","description":"","content":"changed"}""",
            "skills/b/SKILL.md" to """{"name":"b","description":"","content":"changed"}""",
            "skills/a/SKILL.md" to b,
        )
        val tracked = mapOf(
            "skills/z/SKILL.md" to trackedOf("skills", a),
            "skills/b/SKILL.md" to trackedOf("skills", a),
            "skills/a/SKILL.md" to trackedOf("skills", a),
        )
        // 只推真正改过的两条，且按 key 排序（便于单测断言与日志稳定）
        assertEquals(
            listOf("skills/b/SKILL.md", "skills/z/SKILL.md"),
            CloudSyncRules.pendingIncrementalPushes("skills", local, tracked, emptySet()),
        )
    }
}
