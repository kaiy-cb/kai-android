package com.mobileagent.tools

import com.mobileagent.data.repo.AgentPack
import com.mobileagent.data.repo.CloudPackStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `spawn_agents` 的 verify 模式（独立验收子代理）纯逻辑测试。
 *
 * 锁三件事：
 * - `mode="verify"` 能被解析成验收任务（isVerify、只读 target_files、任务书带逐条 PASS/FAIL 要求）；
 * - verify 缺 acceptance 必须报错（没有验收标准就没法验收）；
 * - 未知 mode 仍然报错（research / draft / verify 之外一律拒绝）。
 */
class SpawnAgentsVerifySpecTest {

    private fun obj(json: String): JsonObject =
        Json.parseToJsonElement(json) as JsonObject

    @Test
    fun `parses verify task with acceptance and read-only target files`() {
        val parsed = SpawnAgentsSpec.parseTasks(
            obj(
                """
                {"tasks":[
                  {"title":"独立验收","mode":"verify","task":"核对刚刚的修改是否真的达成了目标",
                   "acceptance":"1) Main.kt 里存在修复代码 2) 构建输出 BUILD SUCCESSFUL",
                   "target_files":["./app/src/Main.kt","app/src/ui/Theme.kt"]}
                ]}
                """.trimIndent(),
            ),
        )
        assertNull(parsed.error)
        assertEquals(1, parsed.tasks.size)
        val task = parsed.tasks[0]
        assertTrue(task.isVerify)
        assertFalse(task.isDraft)
        // 路径规范成工作区相对路径（仍是只读清单，不会写文件）
        assertEquals(listOf("app/src/Main.kt", "app/src/ui/Theme.kt"), task.targetFiles)
        // 任务书必须把「独立验收、逐条 PASS/FAIL、只认可证据」讲清楚
        val full = task.fullTask()
        assertTrue(full.contains("独立验收"))
        assertTrue(full.contains("PASS"))
        assertTrue(full.contains("FAIL"))
        assertTrue(full.contains("不要相信主 Agent"))
        assertTrue(full.contains("构建输出 BUILD SUCCESSFUL"))
    }

    @Test
    fun `verify works without target files but requires acceptance`() {
        // 只给验收标准、不列文件：合法（验收靠搜索/构建输出即可）
        val ok = SpawnAgentsSpec.parseTasks(
            obj("""{"tasks":[{"mode":"verify","task":"核对构建","acceptance":"构建成功且 APK 存在"}]}"""),
        )
        assertNull(ok.error)
        assertEquals(1, ok.tasks.size)
        assertTrue(ok.tasks[0].isVerify)
        assertEquals(emptyList<String>(), ok.tasks[0].targetFiles)
        assertTrue(ok.tasks[0].fullTask().contains("独立验收"))
    }

    @Test
    fun `verify task wording comes from cloud pack with short fallback`() {
        // 2026-10-28 方法论上云：验收任务书正文走云端内容包；验收标准/文件清单仍由本地拼装。
        val parsed = SpawnAgentsSpec.parseTasks(
            obj(
                """{"tasks":[{"mode":"verify","task":"核对构建","acceptance":"构建成功",
                   "target_files":["app/src/Main.kt"]}]}""",
            ),
        )
        val fallback = parsed.tasks[0].fullTask()
        assertTrue("未加载时用短兜底", fallback.contains("独立验收"))
        assertTrue(fallback.contains("app/src/Main.kt"))

        CloudPackStore.install(
            AgentPack(version = 1, prompts = mapOf("subagent.task.verify" to "云端·独立验收任务书")),
        )
        try {
            val cloud = parsed.tasks[0].fullTask()
            assertTrue(cloud.contains("云端·独立验收任务书"))
            assertTrue("验收标准与文件清单不能丢", cloud.contains("构建成功"))
            assertTrue(cloud.contains("app/src/Main.kt"))
        } finally {
            CloudPackStore.clear()
        }
    }

    @Test
    fun `verify without acceptance is rejected`() {
        val parsed = SpawnAgentsSpec.parseTasks(
            obj("""{"tasks":[{"title":"验收","mode":"verify","task":"看看做得对不对"}]}"""),
        )
        assertTrue(parsed.tasks.isEmpty())
        assertNotNull(parsed.error)
        assertTrue(parsed.error!!.contains("acceptance"))
        assertTrue(parsed.error.contains("verify"))
    }

    @Test
    fun `unknown mode is still rejected`() {
        val parsed = SpawnAgentsSpec.parseTasks(
            obj("""{"tasks":[{"mode":"write","task":"写点什么"}]}"""),
        )
        assertTrue(parsed.tasks.isEmpty())
        assertNotNull(parsed.error)
        assertTrue(parsed.error!!.contains("verify"))
        assertTrue(parsed.error.contains("research"))
    }

    @Test
    fun `invalid verify target paths are rejected`() {
        listOf("/sdcard/evil.kt", "../outside.kt").forEach { raw ->
            val parsed = SpawnAgentsSpec.parseTasks(
                obj(
                    """{"tasks":[{"mode":"verify","task":"核对","acceptance":"文件存在", "target_files":["$raw"]}]}""",
                ),
            )
            assertTrue("应拒绝 $raw", parsed.tasks.isEmpty())
            assertNotNull(parsed.error)
        }
    }

    @Test
    fun `research and draft tasks are not verify`() {
        val parsed = SpawnAgentsSpec.parseTasks(
            obj(
                """
                {"tasks":[
                  {"task":"普通调研"},
                  {"mode":"draft","task":"起草","target_files":["src/a.kt"]}
                ]}
                """.trimIndent(),
            ),
        )
        assertNull(parsed.error)
        assertEquals(2, parsed.tasks.size)
        assertFalse(parsed.tasks[0].isVerify)
        assertFalse(parsed.tasks[1].isVerify)
        assertTrue(parsed.tasks[1].isDraft)
    }

    @Test
    fun `two verify tasks may read the same file`() {
        // 只读验收没有写冲突：同一文件允许被两个验收子代理同时核对
        val parsed = SpawnAgentsSpec.parseTasks(
            obj(
                """
                {"tasks":[
                  {"mode":"verify","task":"核对构建","acceptance":"构建通过","target_files":["src/a.kt"]},
                  {"mode":"verify","task":"核对逻辑","acceptance":"逻辑符合需求","target_files":["src/a.kt"]}
                ]}
                """.trimIndent(),
            ),
        )
        assertNull(parsed.error)
        assertEquals(2, parsed.tasks.size)
    }

    @Test
    fun `draft tasks still cannot share a target file`() {
        val parsed = SpawnAgentsSpec.parseTasks(
            obj(
                """
                {"tasks":[
                  {"mode":"draft","task":"A","target_files":["src/a.kt"]},
                  {"mode":"draft","task":"B","target_files":["src/a.kt"]}
                ]}
                """.trimIndent(),
            ),
        )
        assertTrue(parsed.tasks.isEmpty())
        assertTrue(parsed.error!!.contains("同时起草"))
    }
}
