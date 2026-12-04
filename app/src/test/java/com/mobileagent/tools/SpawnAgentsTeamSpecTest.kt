package com.mobileagent.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpawnAgentsTeamSpecTest {

    private fun obj(raw: String) = Json.parseToJsonElement(raw) as JsonObject

    @Test
    fun parsesRolesNamesAndDependencies() {
        val parsed = SpawnAgentsSpec.parseTasks(
            obj(
                """{"team_name":"登录改造","mission":"调研+验收","tasks":[
                    {"name":"调研A","role":"researcher","title":"调研","task":"查登录流程"},
                    {"name":"验收B","role":"verifier","title":"验收","task":"复核","mode":"verify","acceptance":"所有用例通过","depends_on":[1]}
                ]}""",
            ),
        )
        assertNull(parsed.error)
        assertEquals(2, parsed.tasks.size)
        assertEquals("调研A", parsed.tasks[0].agentName)
        assertEquals(com.mobileagent.agent.AgentRole.RESEARCHER, parsed.tasks[0].role)
        assertEquals(listOf(1), parsed.tasks[1].dependsOn)
        assertEquals(com.mobileagent.agent.AgentRole.VERIFIER, parsed.tasks[1].role)
        assertTrue(parsed.tasks[1].fullTask("调研结论：登录走 SSO").contains("调研结论：登录走 SSO"))
        // 2026-11-05：团队任务必须交结构化 handoff；验收任务保持 PASS/FAIL 格式。
        val research = parsed.tasks[0].fullTask()
        assertTrue(research.contains("团队交接格式"))
        assertTrue(research.contains("证据："))
        assertTrue(research.contains("风险："))
        assertFalse(parsed.tasks[1].fullTask().contains("团队交接格式"))
    }

    @Test
    fun infersRoleFromModeWhenMissing() {
        val parsed = SpawnAgentsSpec.parseTasks(
            obj(
                """{"tasks":[
                    {"task":"起草文件","mode":"draft","target_files":["a.kt"]},
                    {"task":"验收","mode":"verify","acceptance":"通过"}
                ]}""",
            ),
        )
        assertNull(parsed.error)
        assertEquals(com.mobileagent.agent.AgentRole.IMPLEMENTER, parsed.tasks[0].role)
        assertEquals(com.mobileagent.agent.AgentRole.VERIFIER, parsed.tasks[1].role)
        assertEquals("实现者1", parsed.tasks[0].agentName)
    }

    @Test
    fun rejectsForwardOrUnknownDependencies() {
        val forward = SpawnAgentsSpec.parseTasks(
            obj("""{"tasks":[{"task":"a","depends_on":[2]},{"task":"b"}]}"""),
        )
        assertNotNull(forward.error)
        val unknown = SpawnAgentsSpec.parseTasks(
            obj("""{"tasks":[{"task":"a","role":"wizard"}]}"""),
        )
        assertNotNull(unknown.error)
    }

    @Test
    fun rendersTeamReportWithRoles() {
        val report = SpawnAgentsSpec.renderReport(
            results = listOf(
                SpawnAgentsSpec.TaskOutcome(
                    title = "调研",
                    ok = true,
                    summary = "结论",
                    steps = 2,
                    toolCalls = 1,
                    hitStepLimit = false,
                    promptTokens = 10,
                    completionTokens = 2,
                    transcript = "",
                    error = null,
                ),
            ),
            elapsedMs = 1_000,
            requested = 1,
            truncated = 0,
            teamName = "登录改造",
            mission = "调研+验收",
            agentRoles = listOf("调研员"),
        )
        assertTrue(report.contains("智能体团队「登录改造」"))
        assertTrue(report.contains("智能体 1（调研员）"))
        assertTrue(report.contains("目标：调研+验收"))
    }
}
