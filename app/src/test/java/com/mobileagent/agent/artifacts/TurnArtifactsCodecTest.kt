package com.mobileagent.agent.artifacts

import com.mobileagent.agent.workspace.WorkspaceChangedFile
import com.mobileagent.agent.workspace.WorkspaceChangesSummary
import com.mobileagent.data.sessionlog.SessionEventEnvelope
import com.mobileagent.tools.PresentedFile
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `turn_artifacts` 事件编解码测试（P0.3）。
 *
 * 重点不是"能编能解"，而是三条生产约束：
 * ① 合法空产物必须可辨识（否则重启后无法压掉上一轮旧卡）；
 * ② 畸形/陌生 payload 绝不能抛（一条坏事件不能让整张卡片消失）；
 * ③ [TurnArtifactsCodec.latest] 只认最后一条、坏事件能跳过（按 seq，不靠列表顺序）。
 */
class TurnArtifactsCodecTest {

    @Test
    fun `encode then decode keeps workspace and presented`() {
        val summary = summary(
            turn = 1,
            cwd = "/sdcard/Download/project",
            files = listOf(
                WorkspaceChangedFile("a.kt", "a.kt", added = 12, deleted = 3),
                WorkspaceChangedFile("bin.so", "bin.so", added = 0, deleted = 0, binary = true),
                WorkspaceChangedFile("big.log", "big.log", added = 0, deleted = 0, oversized = true),
            ),
            total = 5,
            added = 20,
            deleted = 4,
        )
        val presented = listOf(
            PresentedFile("/sdcard/Download/project/out.apk", "可安装的调试包"),
            PresentedFile("/sdcard/Download/project/screen.png"),
        )

        val decoded = requireNotNull(TurnArtifactsCodec.decode(TurnArtifactsCodec.encode(summary, presented))) {
            "合法 payload 必须能解析"
        }

        assertEquals(1, decoded.turn)
        assertEquals("/sdcard/Download/project", decoded.cwd)
        assertEquals(5, decoded.total)
        assertEquals(20L, decoded.added)
        assertEquals(4L, decoded.deleted)
        assertEquals(3, decoded.files.size)
        assertEquals(listOf("a.kt", "bin.so", "big.log"), decoded.files.map { it.path })
        assertEquals(12L, decoded.files[0].added)
        assertEquals(3L, decoded.files[0].deleted)
        assertFalse(decoded.files[0].binary)
        assertTrue(decoded.files[1].binary)
        assertTrue(decoded.files[2].oversized)
        assertEquals(2, decoded.presented.size)
        assertEquals("可安装的调试包", decoded.presented[0].description)
        assertNull("没有说明的交付文件解析为 null（不编空字符串）", decoded.presented[1].description)
        assertFalse(decoded.isEmpty)
    }

    @Test
    fun `empty artifacts are recognisable and reported as empty`() {
        val payload = TurnArtifactsCodec.encode(null, emptyList())
        assertTrue("workspace 字段即使为空也必须在 payload 里", payload.containsKey("workspace"))
        assertTrue("presented 总是数组", payload.containsKey("presented"))

        val decoded = requireNotNull(TurnArtifactsCodec.decode(payload)) {
            "合法空产物不能解析成 null（否则无法压掉上一轮旧卡）"
        }
        assertTrue(decoded.isEmpty)
        assertNull(decoded.turn)
        assertNull(decoded.cwd)
        assertTrue(decoded.files.isEmpty())
        assertTrue(decoded.presented.isEmpty())
    }

    @Test
    fun `payload without known keys is not mistaken for an empty turn`() {
        assertNull(TurnArtifactsCodec.decode(null))
        assertNull(TurnArtifactsCodec.decode(JsonObject(emptyMap())))
        assertNull(TurnArtifactsCodec.decode(buildJsonObject { put("foo", 1) }))
    }

    @Test
    fun `malformed payloads never throw`() {
        val wrongWorkspaceType = buildJsonObject {
            put("workspace", "not-an-object")
            put("presented", buildJsonArray { })
        }
        val wrongPresentedType = buildJsonObject {
            put("workspace", JsonNull)
            put("presented", "not-an-array")
        }
        val garbageFields = buildJsonObject {
            put(
                "workspace",
                buildJsonObject {
                    put("turn", "abc")
                    put("cwd", 42)
                    put("total", "many")
                    put("added", JsonPrimitive(true))
                    put("deleted", "??")
                    put("files", 7)
                },
            )
            put(
                "presented",
                buildJsonArray {
                    add(JsonPrimitive("just-a-string"))
                    add(
                        buildJsonObject {
                            // path 缺失：这条必须被跳过，而不是让整个解析失败
                            put("description", "no path")
                        },
                    )
                },
            )
        }

        // 类型错的工作区/交付数组：视为"不是我们的 payload"，返回 null 让更早的事件兜底。
        assertNull(runCatching { TurnArtifactsCodec.decode(wrongWorkspaceType) }.getOrThrow())
        assertNull(runCatching { TurnArtifactsCodec.decode(wrongPresentedType) }.getOrThrow())

        // 字段级垃圾：不抛；能识别的部分保留，类型不对的字段退化为安全默认值。
        val decoded = requireNotNull(
            runCatching { TurnArtifactsCodec.decode(garbageFields) }.getOrThrow(),
        ) { "字段级垃圾应退化为安全默认，而不是整条 null" }
        assertNull(decoded.turn)
        assertNull(decoded.cwd)
        assertEquals(0, decoded.total)
        assertEquals(0L, decoded.added)
        assertEquals(0L, decoded.deleted)
        assertTrue("files 类型错当作没有文件", decoded.files.isEmpty())
        assertTrue("缺 path 的交付条目被跳过", decoded.presented.isEmpty())
    }

    @Test
    fun `bad file entries are skipped while valid ones stay`() {
        val payload = buildJsonObject {
            put(
                "workspace",
                buildJsonObject {
                    put(
                        "files",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("path", "ok.kt")
                                    put("added", 2)
                                },
                            )
                            add(JsonPrimitive("string-entry"))
                            add(buildJsonObject { put("added", 9) }) // 缺 path
                            add(
                                buildJsonObject {
                                    put("path", "still-ok.kt")
                                    put("display", "src/still-ok.kt")
                                    put("deleted", 5)
                                },
                            )
                        },
                    )
                },
            )
            put("presented", buildJsonArray { })
        }

        val decoded = requireNotNull(TurnArtifactsCodec.decode(payload))
        assertEquals(listOf("ok.kt", "still-ok.kt"), decoded.files.map { it.path })
        assertEquals("display 缺省回退为 path", "ok.kt", decoded.files[0].display)
        assertEquals("src/still-ok.kt", decoded.files[1].display)
        assertEquals(5L, decoded.files[1].deleted)
    }

    @Test
    fun `latest finds the newest event regardless of list order`() {
        val older = TurnArtifactsCodec.encode(summary(added = 1, deleted = 0), emptyList())
        val newer = TurnArtifactsCodec.encode(summary(added = 9, deleted = 2), emptyList())
        // 故意乱序传入：真实日志是顺序的，但读取端不该因此依赖调用方顺序。
        val events = listOf(
            event(seq = 3, payload = newer),
            event(seq = 1, payload = older),
            event(seq = 2, payload = TurnArtifactsCodec.encode(null, emptyList())),
        )

        val latest = requireNotNull(TurnArtifactsCodec.latest(events))
        assertEquals(9L, latest.added)
    }

    @Test
    fun `latest skips broken events instead of losing the card`() {
        val good = TurnArtifactsCodec.encode(summary(added = 7, deleted = 0), emptyList())
        val events = listOf(
            event(seq = 1, payload = good),
            // 最新一条是坏事件（例如旧版本/损坏的 payload）：必须继续往前找。
            event(seq = 2, payload = JsonObject(emptyMap())),
            event(seq = 3, payload = buildJsonObject { put("workspace", "oops") }),
        )

        val latest = requireNotNull(TurnArtifactsCodec.latest(events)) { "坏事件不能把整张卡片弄丢" }
        assertEquals(7L, latest.added)
    }

    @Test
    fun `latest ignores other event types and missing events`() {
        val events = listOf(
            event(seq = 1, type = "workspace_changes", payload = TurnArtifactsCodec.encode(summary(), emptyList())),
            event(seq = 2, type = "presented_files"),
        )
        assertNull(TurnArtifactsCodec.latest(events))
        assertNull(TurnArtifactsCodec.latest(emptyList()))
    }

    // ---------- 辅助 ----------

    private fun summary(
        turn: Int = 1,
        cwd: String = "/sdcard/Download/ws",
        files: List<WorkspaceChangedFile> = emptyList(),
        total: Int = files.size,
        added: Long = files.sumOf { it.added },
        deleted: Long = files.sumOf { it.deleted },
    ) = WorkspaceChangesSummary(
        turn = turn,
        cwd = cwd,
        files = files,
        total = total,
        added = added,
        deleted = deleted,
    )

    private fun event(
        seq: Long,
        type: String = TurnArtifactsCodec.EVENT_TYPE,
        payload: JsonObject = JsonObject(emptyMap()),
    ) = SessionEventEnvelope(
        seq = seq,
        ts = 1_000L + seq,
        type = type,
        conversationId = 7L,
        payload = payload,
    )
}
