package com.mobileagent.tools

import com.mobileagent.agent.AgentRole
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 确定性团队流水线规划器（团队 v2 步 1）。
 *
 * 锁住「结构由代码决定」这条强制力：成员数/角色/依赖/验收标准不随模型自由发挥；
 * 旧 tasks 路径不受影响；报告不含 transcript（省 token）。
 */
class TeamPipelineSpecTest {

    private fun args(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
        buildJsonObject(block)

    // ── research ────────────────────────────────────────────────────────────

    @Test
    fun researchPlansOneMemberPerQuestion() {
        val parsed = TeamPipelineSpec.parseRequest(
            args {
                put("pipeline", "research")
                put("goal", "摸清登录链路")
                putJsonArray("questions") {
                    add(kotlinx.serialization.json.JsonPrimitive("登录入口在哪"))
                    add(kotlinx.serialization.json.JsonPrimitive("会话存储怎么走"))
                }
            },
        )
        val request = (parsed as TeamPipelineSpec.Parsed.Ok).request
        val tasks = TeamPipelineSpec.buildTasks(request)
        // 2 个调研员 + 1 个汇总员
        assertEquals(3, tasks.size)
        assertEquals(2, tasks.count { it.role == AgentRole.RESEARCHER && it.dependsOn.isEmpty() })
        assertEquals("汇总员", tasks.last().agentName)
    }

    @Test
    fun researchCapsMembersAtThreeAndMergesOverflowQuestions() {
        val parsed = TeamPipelineSpec.parseRequest(
            args {
                put("pipeline", "research")
                put("goal", "全链路调研")
                putJsonArray("questions") {
                    (1..5).forEach { add(kotlinx.serialization.json.JsonPrimitive("问题$it")) }
                }
            },
        )
        val request = (parsed as TeamPipelineSpec.Parsed.Ok).request
        val tasks = TeamPipelineSpec.buildTasks(request)
        // 3 个调研 + 1 汇总
        assertEquals(4, tasks.size)
        // 问题 4/5 不静默丢弃：并入第 3 个成员的任务书
        val third = tasks[2].task
        assertTrue(third.contains("问题3"))
        assertTrue(third.contains("问题4"))
        assertTrue(third.contains("问题5"))
    }

    @Test
    fun researchSynthesizerDependsOnAllResearchMembers() {
        val parsed = TeamPipelineSpec.parseRequest(
            args {
                put("pipeline", "research")
                put("goal", "g")
                putJsonArray("questions") {
                    (1..3).forEach { add(kotlinx.serialization.json.JsonPrimitive("q$it")) }
                }
            },
        )
        val tasks = TeamPipelineSpec.buildTasks((parsed as TeamPipelineSpec.Parsed.Ok).request)
        assertEquals(listOf(1, 2, 3), tasks.last().dependsOn)
    }

    @Test
    fun researchWithoutQuestionsUsesGoalAsSingleQuestion() {
        val parsed = TeamPipelineSpec.parseRequest(
            args {
                put("pipeline", "research")
                put("goal", "给登录页加记住我")
            },
        )
        val tasks = TeamPipelineSpec.buildTasks((parsed as TeamPipelineSpec.Parsed.Ok).request)
        assertEquals(2, tasks.size) // 1 调研 + 1 汇总
        assertTrue(tasks[0].task.contains("给登录页加记住我"))
    }

    // ── draft ───────────────────────────────────────────────────────────────

    @Test
    fun draftSplitsTargetFilesIntoDisjointGroups() {
        val parsed = TeamPipelineSpec.parseRequest(
            args {
                put("pipeline", "draft")
                put("goal", "实现登录页")
                putJsonArray("target_files") {
                    add(kotlinx.serialization.json.JsonPrimitive("app/src/main/java/A.kt"))
                    add(kotlinx.serialization.json.JsonPrimitive("app/src/main/java/B.kt"))
                    add(kotlinx.serialization.json.JsonPrimitive("app/src/main/java/C.kt"))
                }
            },
        )
        val tasks = TeamPipelineSpec.buildTasks((parsed as TeamPipelineSpec.Parsed.Ok).request)
        assertEquals(3, tasks.size)
        val all = tasks.flatMap { it.targetFiles }
        assertEquals(3, all.size)
        assertEquals(3, all.toSet().size) // 互不重叠
        assertTrue(tasks.all { it.isDraft })
        assertTrue(tasks.all { it.role == AgentRole.IMPLEMENTER })
    }

    @Test
    fun draftRejectsInvalidTargetPaths() {
        val parsed = TeamPipelineSpec.parseRequest(
            args {
                put("pipeline", "draft")
                put("goal", "g")
                putJsonArray("target_files") { add(kotlinx.serialization.json.JsonPrimitive("/etc/passwd")) }
            },
        )
        assertTrue(parsed is TeamPipelineSpec.Parsed.Error)
        assertTrue((parsed as TeamPipelineSpec.Parsed.Error).message.contains("相对路径"))
    }

    @Test
    fun draftWithoutTargetFilesIsRejected() {
        val parsed = TeamPipelineSpec.parseRequest(
            args {
                put("pipeline", "draft")
                put("goal", "g")
            },
        )
        assertTrue(parsed is TeamPipelineSpec.Parsed.Error)
    }

    // ── verify ──────────────────────────────────────────────────────────────

    @Test
    fun verifyBuildsCriteriaIdsAndPassFailContract() {
        val parsed = TeamPipelineSpec.parseRequest(
            args {
                put("pipeline", "verify")
                put("goal", "登录页加记住我")
                put("acceptance", "勾选后冷启动仍登录\n取消勾选不再自动登录")
                putJsonArray("target_files") { add(kotlinx.serialization.json.JsonPrimitive("app/LoginStore.kt")) }
            },
        )
        val request = (parsed as TeamPipelineSpec.Parsed.Ok).request
        val tasks = TeamPipelineSpec.buildTasks(request)
        assertEquals(1, tasks.size)
        val verify = tasks[0]
        assertTrue(verify.isVerify)
        assertEquals(AgentRole.VERIFIER, verify.role)
        assertTrue(verify.task.contains("C1"))
        assertTrue(verify.task.contains("C2"))
        assertTrue(verify.task.contains("VERDICT: PASS"))
        assertTrue(verify.task.contains("app/LoginStore.kt"))
    }

    @Test
    fun verifyRequiresTargetFilesOrEvidence() {
        val parsed = TeamPipelineSpec.parseRequest(
            args {
                put("pipeline", "verify")
                put("goal", "g")
            },
        )
        assertTrue(parsed is TeamPipelineSpec.Parsed.Error)
        assertTrue((parsed as TeamPipelineSpec.Parsed.Error).message.contains("空验收"))
        // 有证据即可（没有 target_files）
        val withEvidence = TeamPipelineSpec.parseRequest(
            args {
                put("pipeline", "verify")
                put("goal", "g")
                putJsonArray("evidence") { add(kotlinx.serialization.json.JsonPrimitive("BUILD SUCCESSFUL")) }
            },
        )
        assertTrue(withEvidence is TeamPipelineSpec.Parsed.Ok)
    }

    // ── 通用 ────────────────────────────────────────────────────────────────

    @Test
    fun unknownPipelineIsRejectedWithActionableError() {
        val parsed = TeamPipelineSpec.parseRequest(
            args {
                put("pipeline", "review")
                put("goal", "g")
            },
        )
        assertTrue(parsed is TeamPipelineSpec.Parsed.Error)
        val message = (parsed as TeamPipelineSpec.Parsed.Error).message
        assertTrue(message.contains("research"))
        assertTrue(message.contains("draft"))
        assertTrue(message.contains("verify"))
    }

    @Test
    fun legacyTasksPayloadStillParsesWhenPipelineAbsent() {
        val legacy = buildJsonObject {
            putJsonArray("tasks") {
                add(
                    buildJsonObject {
                        put("task", "只读检查下载目录")
                    },
                )
            }
        }
        val parsed = SpawnAgentsSpec.parseTasks(legacy)
        assertEquals(1, parsed.tasks.size)
        assertTrue(parsed.error == null)
    }

    @Test
    fun stageReportExcludesTranscriptsAndEndsWithNextAction() {
        val outcomes = listOf(
            SpawnAgentsSpec.TaskOutcome(
                title = "调研1",
                ok = true,
                summary = "结论摘要：登录入口在 LoginScreen.kt:42",
                steps = 6,
                toolCalls = 4,
                hitStepLimit = false,
                promptTokens = 12_000,
                completionTokens = 900,
                transcript = "SECRET_TRANSCRIPT_SHOULD_NOT_LEAK",
                error = null,
            ),
        )
        val report = TeamPipelineSpec.renderStageReport(
            stage = TeamPipelineSpec.Stage.RESEARCH,
            outcomes = outcomes,
            elapsedMs = 96_000,
            teamName = "登录改造",
            mission = "摸清登录链路",
        )
        assertTrue(report.contains("阶段"))
        assertTrue(report.contains("结论摘要"))
        assertTrue(report.contains("下一步："))
        assertFalse(report.contains("SECRET_TRANSCRIPT_SHOULD_NOT_LEAK"))
    }

    @Test
    fun reportMarksFailedMembersAndDegraded() {
        val outcomes = listOf(
            SpawnAgentsSpec.TaskOutcome(
                title = "调研1",
                ok = false,
                summary = "",
                steps = 0,
                toolCalls = 0,
                hitStepLimit = false,
                promptTokens = 0,
                completionTokens = 0,
                transcript = "",
                error = "子代理超时",
            ),
        )
        val report = TeamPipelineSpec.renderStageReport(
            stage = TeamPipelineSpec.Stage.VERIFY,
            outcomes = outcomes,
            elapsedMs = 1_000,
            degraded = true,
        )
        assertTrue(report.contains("已降级"))
        assertTrue(report.contains("失败"))
        assertTrue(report.contains("子代理超时"))
    }

    @Test
    fun maxTasksCapsMemberCount() {
        val parsed = TeamPipelineSpec.parseRequest(
            args {
                put("pipeline", "research")
                put("goal", "g")
                putJsonArray("questions") {
                    (1..3).forEach { add(kotlinx.serialization.json.JsonPrimitive("q$it")) }
                }
            },
        ) as TeamPipelineSpec.Parsed.Ok
        val tasks = TeamPipelineSpec.buildTasks(parsed.request, maxTasks = 2)
        assertEquals(2, tasks.size)
        // 空间不足时保留调研、不生成汇总（摘要由代码在报告层降级，不静默丢任务）
        assertTrue(tasks.all { it.agentName != "汇总员" })
    }

    @Test
    fun pipelineRequestIsJsonIndependentOfModelTasks() {
        // 同时给 pipeline 和 tasks：pipeline 分支不读 tasks（结构由代码决定）。
        val payload = Json.parseToJsonElement(
            """
            {"pipeline":"verify","goal":"g","evidence":["BUILD SUCCESSFUL"],
             "tasks":[{"task":"模型乱写的任务"}]}
            """.trimIndent(),
        ) as kotlinx.serialization.json.JsonObject
        val parsed = TeamPipelineSpec.parseRequest(payload)
        assertTrue(parsed is TeamPipelineSpec.Parsed.Ok)
        val tasks = TeamPipelineSpec.buildTasks((parsed as TeamPipelineSpec.Parsed.Ok).request)
        assertEquals(1, tasks.size)
        assertTrue(tasks[0].isVerify)
    }
}
