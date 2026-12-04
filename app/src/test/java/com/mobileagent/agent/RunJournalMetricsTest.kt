package com.mobileagent.agent

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

/**
 * 任务级指标（2026-11-08 P0）：步数/toolCalls/输入输出 token/档位/状态/起止时间落 RunJournal。
 * 这是后续 A/B 的数据来源，不能只靠截图估。
 */
@RunWith(RobolectricTestRunner::class)
class RunJournalMetricsTest {

    private val ctx: Context = RuntimeEnvironment.getApplication()

    private fun clear(convId: Long) {
        RunJournalStore.snapshot(ctx, convId)?.let { RunJournalStore.dismiss(ctx, convId) }
        File(ctx.filesDir, "run-journal").deleteRecursively()
    }

    @Test
    fun `metrics are persisted and finished time is set`() {
        val convId = 987_654_321L
        clear(convId)
        try {
            RunJournalStore.begin(
                ctx, convId, "run-1", "测试任务",
                requestedLevel = "auto",
                effectiveLevel = "reverse",
            )
            var j = RunJournalStore.snapshot(ctx, convId)!!
            assertEquals("running", j.status)
            assertEquals("auto", j.requestedLevel)
            assertEquals("reverse", j.effectiveLevel)
            assertNull(j.finishedAt)

            RunJournalStore.update(
                ctx, convId, "run-1", step = 3, lastText = "进度",
                toolCalls = 5, promptTokens = 1_200, completionTokens = 300,
            )
            j = RunJournalStore.snapshot(ctx, convId)!!
            assertEquals(3, j.step)
            assertEquals(5, j.toolCalls)
            assertEquals(1_200L, j.promptTokens)
            assertEquals(300L, j.completionTokens)

            RunJournalStore.finish(ctx, convId, "run-1", "completed")
            j = RunJournalStore.snapshot(ctx, convId)!!
            assertEquals("completed", j.status)
            assertNotNull("结束时间必须落盘", j.finishedAt)
        } finally {
            clear(convId)
        }
    }

    @Test
    fun `stale runId updates are ignored`() {
        val convId = 111_222_333L
        clear(convId)
        try {
            RunJournalStore.begin(ctx, convId, "run-a", "任务A")
            RunJournalStore.update(ctx, convId, "run-b", step = 9)
            val j = RunJournalStore.snapshot(ctx, convId)!!
            assertEquals("旧 runId 不能覆盖新任务", 0, j.step)
        } finally {
            clear(convId)
        }
    }

    @Test
    fun `agent loop wires metrics into the journal`() {
        val src = listOf(
            File("src/main/java/com/mobileagent/agent/AgentLoop.kt"),
            File("app/src/main/java/com/mobileagent/agent/AgentLoop.kt"),
        ).firstOrNull { it.isFile }?.readText() ?: error("找不到 AgentLoop.kt")
        org.junit.Assert.assertTrue("必须累计输出 token", src.contains("outputTokensTotal += completionTokens ?: 0"))
        org.junit.Assert.assertTrue("必须累计工具调用", src.contains("toolCallsTotal += result.toolCalls.size"))
        org.junit.Assert.assertTrue(
            "收尾指标必须落 RunJournal",
            src.contains("promptTokens = flowUsages.sum().toLong()") &&
                src.contains("completionTokens = outputTokensTotal.toLong()"),
        )
        org.junit.Assert.assertTrue("begin 必须记录档位", src.contains("effectiveLevel = agentSpec.effective.id"))
        org.junit.Assert.assertTrue(
            "工具路径与收尾路径都必须落指标（否则问答/最后一步永远是 0）",
            src.split("promptTokens = flowUsages.sum().toLong()").size - 1 >= 2,
        )
    }
}
