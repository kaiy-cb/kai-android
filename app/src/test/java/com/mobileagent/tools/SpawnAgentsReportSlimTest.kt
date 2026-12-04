package com.mobileagent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 成本修复（2026-11-08）：spawn_agents 回灌父代理的团队报告瘦身。
 *
 * 真机证据：子代理任务 213.4s / 输入 122k。旧 `renderReport` 把每个成员最多 6,000 字符的
 * transcript 原样塞回主上下文（docs/DESIGN-TOKEN-COST.md P0-4：4 任务 ≈ 24,000 字符一次，
 * 且这条工具消息之后每步都随历史重发）。
 *
 * 现在（纯函数，可在 JVM 直接测）：
 * - 单成员结论 ≤ [SpawnAgentsSpec.MAX_RESULT_SUMMARY_CHARS]（1,500，首尾都留）；
 * - 单成员过程记录 ≤ [SpawnAgentsSpec.MAX_TRANSCRIPT_IN_REPORT_CHARS]（600，只留线索）；
 * - 整份报告 ≤ [SpawnAgentsSpec.MAX_REPORT_CHARS]（6,000）+ 指路提示"完整内容在团队面板/日志"。
 */
class SpawnAgentsReportSlimTest {

    private fun outcome(
        title: String = "任务",
        ok: Boolean = true,
        summary: String = "结论",
        transcript: String = "",
        error: String? = null,
    ) = SpawnAgentsSpec.TaskOutcome(
        title = title,
        ok = ok,
        summary = summary,
        steps = 3,
        toolCalls = 2,
        hitStepLimit = false,
        promptTokens = 1_000,
        completionTokens = 200,
        transcript = transcript,
        error = error,
    )

    @Test
    fun `short summary and transcript are untouched`() {
        assertEquals("结论", SpawnAgentsSpec.capResultSummary("  结论  "))
        assertEquals("回复：查到了", SpawnAgentsSpec.capTranscript("回复：查到了"))
    }

    @Test
    fun `per-task summary is capped with head and tail kept`() {
        val long = "HEAD结论" + "x".repeat(8_000) + "TAIL未完成"
        val capped = SpawnAgentsSpec.capResultSummary(long)
        assertTrue("保留开头结论", capped.startsWith("HEAD结论"))
        assertTrue("保留结尾（交接里的未完成/风险）", capped.contains("TAIL未完成"))
        assertTrue(
            "单结论不超过 1,500（另加省略标记）",
            capped.length <= SpawnAgentsSpec.MAX_RESULT_SUMMARY_CHARS + 80,
        )
    }

    @Test
    fun `per-task transcript is capped to a clue`() {
        val capped = SpawnAgentsSpec.capTranscript("y".repeat(6_000))
        assertTrue(
            "过程记录不超过 600（另加省略标记）",
            capped.length <= SpawnAgentsSpec.MAX_TRANSCRIPT_IN_REPORT_CHARS + 80,
        )
    }

    @Test
    fun `whole report is capped and points at the team panel`() {
        val results = (1..6).map { i ->
            outcome(
                title = "成员$i",
                summary = "结论$i" + "S".repeat(5_000),
                transcript = "过程$i" + "T".repeat(6_000),
            )
        }
        val report = SpawnAgentsSpec.renderReport(results, elapsedMs = 60_000, requested = 6, truncated = 0)
        assertTrue(
            "整份报告必须封顶（6k + 指路提示）",
            report.length <= SpawnAgentsSpec.MAX_REPORT_CHARS + 200,
        )
        assertTrue("必须告诉父代理完整报告在哪", report.contains("团队面板"))
        assertTrue("头部（团队总览）要保留", report.contains("6 个任务"))
        assertFalse("不能把 6k 过程记录原样回灌", report.contains("T".repeat(6_000)))
    }

    @Test
    fun `two-task report keeps both conclusions without total truncation`() {
        val results = listOf(
            outcome(title = "调研A", summary = "A结论" + "a".repeat(1_200)),
            outcome(title = "调研B", summary = "B结论" + "b".repeat(1_200)),
        )
        val report = SpawnAgentsSpec.renderReport(results, elapsedMs = 1_000, requested = 2, truncated = 0)
        assertTrue(report.contains("A结论"))
        assertTrue(report.contains("B结论"))
        assertTrue("2 个任务在 6k 内不该被总截断", report.contains("调研B"))
        assertTrue(report.length <= SpawnAgentsSpec.MAX_REPORT_CHARS + 200)
    }

    @Test
    fun `capReport leaves short report alone and caps long one`() {
        assertEquals("短报告", SpawnAgentsSpec.capReport("短报告"))
        val long = SpawnAgentsSpec.capReport("z".repeat(SpawnAgentsSpec.MAX_REPORT_CHARS * 2))
        assertTrue(long.length <= SpawnAgentsSpec.MAX_REPORT_CHARS + 200)
        assertTrue(long.contains("团队面板"))
    }

    // ---------------------------------------------------------------- 接线守卫（真实入口路径）

    @Test
    fun `spawn agents tool routes both report paths through the cap`() {
        val src = source("tools/SpawnAgentsTool.kt")
        assertTrue("pipeline 报告出口必须过 capReport", src.contains("SpawnAgentsSpec.capReport("))
        assertTrue("renderReport 内部必须限长单结论", src.contains("capResultSummary("))
        assertTrue("renderReport 内部必须限长过程记录", src.contains("capTranscript("))
    }

    private fun source(rel: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/$rel"),
            File("app/src/main/java/com/mobileagent/$rel"),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到 $rel（工作目录=${File(".").absolutePath}）", found != null)
        return found!!.readText()
    }
}
