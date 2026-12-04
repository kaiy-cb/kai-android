package com.mobileagent.tools

import com.mobileagent.data.repo.AgentPack
import com.mobileagent.data.repo.CloudPackStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `spawn_agents` 的纯逻辑测试：任务解析上限 + 汇总报告结构。
 * （真正的并发执行/模型调用靠 SubagentRunner 与真机验证，这里只锁不依赖 Android 的部分。）
 */
class SpawnAgentsSpecTest {

    private fun obj(json: String): JsonObject =
        Json.parseToJsonElement(json) as JsonObject

    @Test
    fun parsesTasksWithTitleAndAcceptance() {
        val parsed = SpawnAgentsSpec.parseTasks(
            obj(
                """
                {"tasks":[
                  {"title":"检查登录","task":"读 /sdcard/a.md 并总结登录流程","acceptance":"给出文件路径"},
                  {"task":"查 Android 15 后台保活做法"}
                ]}
                """.trimIndent(),
            ),
        )
        assertEquals(2, parsed.tasks.size)
        assertEquals("检查登录", parsed.tasks[0].title)
        assertTrue(parsed.tasks[0].fullTask().contains("验收标准"))
        // 没给 title 时用任务正文生成可读标签（2026-10-27 起不再固定叫"任务2"）
        assertEquals("查 Android 15 后台保活做法", parsed.tasks[1].title)
        assertEquals(0, parsed.truncated)
    }

    @Test
    fun capsTaskCountAndReportsTruncation() {
        val parsed = SpawnAgentsSpec.parseTasks(
            obj("""{"tasks":[{"task":"a"},{"task":"b"},{"task":"c"},{"task":"d"},{"task":"e"}]}"""),
            maxTasks = 3,
        )
        assertEquals(3, parsed.tasks.size)
        assertEquals(2, parsed.truncated)
    }

    @Test
    fun rejectsEmptyOrMalformedTasks() {
        assertTrue(SpawnAgentsSpec.parseTasks(obj("""{}""")).tasks.isEmpty())
        assertTrue(SpawnAgentsSpec.parseTasks(obj("""{"tasks":[]}""")).tasks.isEmpty())
        // task 为空的条目被跳过；全空时给出错误
        val parsed = SpawnAgentsSpec.parseTasks(obj("""{"tasks":[{"title":"x"},{"task":"  "}]}"""))
        assertTrue(parsed.tasks.isEmpty())
        assertTrue(parsed.error != null)
        // tasks 不是数组
        assertTrue(SpawnAgentsSpec.parseTasks(obj("""{"tasks":"oops"}""")).error != null)
    }

    @Test
    fun rendersReportWithSummaryAndTranscript() {
        val report = SpawnAgentsSpec.renderReport(
            results = listOf(
                SpawnAgentsSpec.TaskOutcome(
                    title = "任务A",
                    ok = true,
                    summary = "结论A",
                    steps = 3,
                    toolCalls = 2,
                    hitStepLimit = false,
                    promptTokens = 1200,
                    completionTokens = 300,
                    transcript = "回复：查到了",
                    error = null,
                ),
                SpawnAgentsSpec.TaskOutcome(
                    title = "任务B",
                    ok = false,
                    summary = "",
                    steps = 0,
                    toolCalls = 0,
                    hitStepLimit = false,
                    promptTokens = 0,
                    completionTokens = 0,
                    transcript = "",
                    error = "超时",
                ),
            ),
            elapsedMs = 12_300,
            requested = 2,
            truncated = 0,
        )
        assertTrue(report.contains("成功 1 / 失败 1"))
        assertTrue(report.contains("任务 1：任务A【完成】"))
        assertTrue(report.contains("结论A"))
        assertTrue(report.contains("子代理对话记录"))
        assertTrue(report.contains("任务 2：任务B【失败】"))
        assertTrue(report.contains("超时"))
        assertTrue(report.contains("输入 1.2k"))
        assertFalse(report.contains("未执行"))
    }

    // ---------- draft 模式（子代理只起草、不直接写工作区） ----------

    @Test
    fun parsesDraftTaskAndNormalizesTargetPaths() {
        val parsed = SpawnAgentsSpec.parseTasks(
            obj(
                """
                {"tasks":[
                  {"title":"写UI","mode":"draft","task":"给计算器写界面","target_files":["./app/src/Main.kt","app/src/ui/Theme.kt"]}
                ]}
                """.trimIndent(),
            ),
        )
        assertEquals(1, parsed.tasks.size)
        val t = parsed.tasks[0]
        assertTrue(t.isDraft)
        assertEquals(listOf("app/src/Main.kt", "app/src/ui/Theme.kt"), t.targetFiles)
        // 任务书里必须带上目标文件与严格输出格式，否则子代理不知道怎么写
        assertTrue(t.fullTask().contains("app/src/Main.kt"))
        assertTrue(t.fullTask().contains(SpawnAgentsSpec.DRAFT_MARKER_OPEN))
        assertTrue(t.fullTask().contains(SpawnAgentsSpec.DRAFT_MARKER_CLOSE))
    }

    @Test
    fun rejectsInvalidDraftTargets() {
        // draft 但没有 target_files
        val missing = SpawnAgentsSpec.parseTasks(obj("""{"tasks":[{"mode":"draft","task":"写"}]}"""))
        assertTrue(missing.tasks.isEmpty())
        assertTrue(missing.error!!.contains("target_files"))

        // 绝对路径 / 越界路径
        listOf("/sdcard/evil.kt", "../outside.kt", "a/../../b.kt").forEach { raw ->
            val p = SpawnAgentsSpec.parseTasks(
                obj("""{"tasks":[{"mode":"draft","task":"写","target_files":["$raw"]}]}"""),
            )
            assertTrue("应拒绝 $raw", p.tasks.isEmpty())
            assertTrue(p.error != null)
        }

        // 未知 mode
        val badMode = SpawnAgentsSpec.parseTasks(obj("""{"tasks":[{"mode":"write","task":"x"}]}"""))
        assertTrue(badMode.error != null)
    }

    @Test
    fun rejectsTwoDraftsOnSameFile() {
        val p = SpawnAgentsSpec.parseTasks(
            obj(
                """
                {"tasks":[
                  {"mode":"draft","task":"A","target_files":["src/a.kt"]},
                  {"mode":"draft","task":"B","target_files":["src/a.kt"]}
                ]}
                """.trimIndent(),
            ),
        )
        assertTrue(p.tasks.isEmpty())
        assertTrue(p.error!!.contains("同时起草"))
        assertTrue(p.error.contains("src/a.kt"))
    }

    @Test
    fun parsesDraftFilesFromSubagentReply() {
        val reply = """
            下面是草稿：
            === FILE: app/src/Main.kt ===
            package demo
            fun main() {}
            === END FILE ===
            === FILE: app/src/Theme.kt ===
            package demo
            val color = 1
            === END FILE ===
            === FILE: not/allowed.kt ===
            evil
            === END FILE ===
        """.trimIndent()
        val parsed = SpawnAgentsSpec.parseDraftFiles(
            reply,
            listOf("app/src/Main.kt", "app/src/Theme.kt"),
        )
        assertEquals(2, parsed.contents.size)
        assertTrue(parsed.contents["app/src/Main.kt"]!!.contains("package demo"))
        assertTrue(parsed.contents["app/src/Main.kt"]!!.contains("fun main"))
        assertTrue(parsed.contents["app/src/Theme.kt"]!!.contains("val color"))
        // 没声明的路径不能进来
        assertFalse(parsed.contents.containsKey("not/allowed.kt"))
        assertTrue(parsed.missing.isEmpty())
    }

    @Test
    fun draftParseReportsMissingFiles() {
        val reply = "=== FILE: a.kt ===\nbody\n=== END FILE ==="
        val parsed = SpawnAgentsSpec.parseDraftFiles(reply, listOf("a.kt", "b.kt"))
        assertEquals(setOf("a.kt"), parsed.contents.keys)
        assertEquals(listOf("b.kt"), parsed.missing)
    }

    @Test
    fun reportShowsDraftStagingPath() {
        val report = SpawnAgentsSpec.renderReport(
            results = listOf(
                SpawnAgentsSpec.TaskOutcome(
                    title = "写UI",
                    ok = true,
                    summary = "起草 1 个文件",
                    steps = 2,
                    toolCalls = 1,
                    hitStepLimit = false,
                    promptTokens = 0,
                    completionTokens = 0,
                    transcript = "",
                    error = null,
                    drafts = listOf(
                        SpawnAgentsSpec.DraftFile(
                            target = "app/src/Main.kt",
                            stagedPath = "/sdcard/KAI/sessions/1/subagent-drafts/1/task1/app/src/Main.kt",
                            chars = 120,
                        ),
                    ),
                ),
            ),
            elapsedMs = 1_000,
            requested = 1,
            truncated = 0,
        )
        assertTrue(report.contains("草稿文件"))
        assertTrue(report.contains("app/src/Main.kt"))
        assertTrue(report.contains("subagent-drafts"))
        // 2026-10-28 落盘提示上云：本地兜底只需说清"没写入工作区 + 用 apply_draft"
        assertTrue(report.contains("未写入工作区"))
        assertTrue(report.contains("apply_draft"))
    }

    @Test
    fun reportDraftHintComesFromCloudPack() {        CloudPackStore.install(
            AgentPack(version = 1, prompts = mapOf("subagent.draft_apply_hint" to "云端·草稿落盘说明")),
        )
        try {
            val report = SpawnAgentsSpec.renderReport(
                results = listOf(
                    SpawnAgentsSpec.TaskOutcome(
                        title = "写UI",
                        ok = true,
                        summary = "起草 1 个文件",
                        steps = 2,
                        toolCalls = 1,
                        hitStepLimit = false,
                        promptTokens = 0,
                        completionTokens = 0,
                        transcript = "",
                        error = null,
                        drafts = listOf(SpawnAgentsSpec.DraftFile("a.kt", "/tmp/a.kt", 3)),
                    ),
                ),
                elapsedMs = 1,
                requested = 1,
                truncated = 0,
            )
            assertTrue(report.contains("云端·草稿落盘说明"))
        } finally {
            CloudPackStore.clear()
        }
    }

    /**
     * 2026-11-01 审计 P1：子代理 180s 超时以前会以 CancellationException 逃出工具层，
     * 把整轮任务打成 `IllegalStateException("Required value was null.")`。
     * 现在超时必须变成"可读的失败结果"（带秒数、可重试），且保留已产生的过程记录。
     */
    @Test
    fun timeoutOutcomeIsReadableAndRetryable() {
        val spec = SpawnAgentsSpec.parseTasks(
            obj("""{"tasks":[{"title":"调研","task":"查资料并给结论"}]}"""),
        ).tasks.first()
        val out = SpawnAgentsSpec.timeoutOutcome(spec, 180)
        assertFalse(out.ok)
        assertTrue("超时错误要写清秒数：" + out.error, out.error!!.contains("180"))
        assertTrue("超时结果要提示可重试/缩小任务：" + out.error, out.error!!.contains("重试"))
        // 工具层会用 copy(transcript=...) 保留已产生过程，不能被吞掉
        val withTrace = out.copy(transcript = "已调研到的事实")
        assertTrue(withTrace.transcript.contains("已调研"))
    }
}
