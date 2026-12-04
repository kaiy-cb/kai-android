package com.mobileagent.agent

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentTeamTest {

    @Test
    fun roleParsingAndModeInference() {
        assertEquals(AgentRole.RESEARCHER, AgentRole.fromId("researcher"))
        assertEquals(AgentRole.REVIEWER, AgentRole.fromId("reviewer"))
        assertEquals(AgentRole.IMPLEMENTER, AgentRole.fromId("实现者"))
        assertNull(AgentRole.fromId("unknown"))
        assertEquals(AgentRole.IMPLEMENTER, AgentRole.inferFromMode("draft"))
        assertEquals(AgentRole.VERIFIER, AgentRole.inferFromMode("verify"))
        assertEquals(AgentRole.RESEARCHER, AgentRole.inferFromMode("research"))
    }

    @Test
    fun storeTracksTeamLifecycle() {
        val convId = 990001L
        AgentTeamStore.clear(convId)
        val run = AgentTeamStore.start(
            conversationId = convId,
            teamName = "登录改造小组",
            mission = "调研并验收登录改造",
            tasks = listOf(
                TeamTaskState(1, "调研", "调研员A", AgentRole.RESEARCHER),
                TeamTaskState(2, "验收", "验收员B", AgentRole.VERIFIER, dependsOn = listOf(1)),
            ),
        )
        assertEquals(2, run.total)
        assertEquals(2, run.pending)

        AgentTeamStore.updateTask(convId, 1) {
            it.copy(
                status = TeamTaskStatus.DONE,
                summary = "结论 A",
                steps = 3,
                promptTokens = 100,
                completionTokens = 20,
                startedAt = 1000L,
                finishedAt = 2000L,
            )
        }
        AgentTeamStore.updateTask(convId, 2) { it.copy(status = TeamTaskStatus.RUNNING) }
        AgentTeamStore.postMessage(convId, "调研员A", null, "result", "结论 A")

        val mid = AgentTeamStore.current(convId)!!
        assertEquals(1, mid.done)
        assertEquals(1, mid.running)
        assertEquals(120, mid.promptTokens + mid.completionTokens)
        assertEquals(1, mid.messages.size)

        AgentTeamStore.finish(convId)
        val done = AgentTeamStore.current(convId)!!
        assertEquals(AgentTeamRun.STATUS_COMPLETED, done.status)
        assertTrue(done.finishedAt > 0L)
        assertNotNull(done.messages.lastOrNull { it.kind == "summary" })
    }

    @Test
    fun runRoundTripsThroughJson() {
        val run = AgentTeamRun(
            conversationId = 7L,
            teamName = "调研队",
            mission = "调研",
            tasks = listOf(
                TeamTaskState(
                    index = 1,
                    title = "调研",
                    agentName = "调研员A",
                    role = AgentRole.RESEARCHER,
                    dependsOn = listOf(),
                    status = TeamTaskStatus.DONE,
                    summary = "结论",
                ),
            ),
            messages = listOf(TeamMessage("m1", "调研员A", null, "result", "结论")),
        )
        val raw = Json.encodeToString(run)
        val back = Json.decodeFromString<AgentTeamRun>(raw)
        assertEquals(run.teamName, back.teamName)
        assertEquals(run.tasks, back.tasks)
        assertEquals(run.messages, back.messages)
    }

    @Test
    fun appendTranscriptIsCapped() {
        val convId = 990002L
        AgentTeamStore.clear(convId)
        AgentTeamStore.start(
            convId,
            "团队",
            "",
            listOf(TeamTaskState(1, "调研", "调研员A", AgentRole.RESEARCHER)),
        )
        repeat(500) { AgentTeamStore.appendTranscript(convId, 1, "x".repeat(40)) }
        val transcript = AgentTeamStore.current(convId)!!.tasks.first().transcript
        assertTrue(transcript.length <= 6_000)
        AgentTeamStore.clear(convId)
    }
}
