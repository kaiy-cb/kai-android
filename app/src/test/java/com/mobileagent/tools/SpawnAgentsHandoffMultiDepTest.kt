package com.mobileagent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 多依赖交接不能丢成员（2026-11-06 真机 pipeline research 发现）。
 *
 * 事故：汇总员 depends_on=[1,2]，两份调研摘要分别 4788 / 3692 字；旧实现把拼接后的
 * 交接整体 `take(4000)` → 第 2 份被整段截掉，汇总员在报告里写"只收到调研员A一份摘要"，
 * 导致漏掉"最大文件排行"结论。现在每个依赖先各自限长 [SpawnAgentsSpec.MAX_HANDOFF_PER_DEP]，
 * 总上限放到 [SpawnAgentsSpec.MAX_HANDOFF_TOTAL_CHARS]，保证每份都进得去。
 */
class SpawnAgentsHandoffMultiDepTest {

    private fun spec(): SpawnAgentsSpec.TaskSpec = SpawnAgentsSpec.TaskSpec(
        title = "汇总调研结论",
        task = "合并去重",
        acceptance = "五段式摘要",
        agentName = "汇总员",
    )

    @Test
    fun capHandoffKeepsPrefixAndMarksTruncation() {
        val long = "结论开头." + "x".repeat(5_000)
        val capped = SpawnAgentsSpec.capHandoff(long)
        assertTrue(capped.length <= SpawnAgentsSpec.MAX_HANDOFF_PER_DEP + 10)
        assertTrue(capped.startsWith("结论开头."))
        assertTrue(capped.endsWith("（已截断）"))
        assertEquals("短摘要", SpawnAgentsSpec.capHandoff("  短摘要  "))
    }

    @Test
    fun fullTaskKeepsEveryDependencySummaryEvenWhenLarge() {
        val depA = "任务1 调研员A（调研1）：" + SpawnAgentsSpec.capHandoff("A".repeat(4_788))
        val depB = "任务2 调研员B（调研2）：" + SpawnAgentsSpec.capHandoff("B".repeat(3_692))
        val context = listOf(depA, depB).joinToString("\n\n")
        val task = spec().fullTask(context)
        assertTrue("必须保留第 1 份交接", task.contains("调研员A"))
        assertTrue("必须保留第 2 份交接（旧 bug 会整段丢掉）", task.contains("调研员B"))
        assertTrue("两份内容都要在", task.contains("A".repeat(100)) && task.contains("B".repeat(100)))
    }

    @Test
    fun fullTaskCapsTotalHandoffSize() {
        val ctx = (1..8).joinToString("\n\n") { i ->
            "任务$i 调研员$i：${"Z".repeat(SpawnAgentsSpec.MAX_HANDOFF_PER_DEP)}"
        }
        val task = spec().fullTask(ctx)
        // 交接部分不超过总上限（其余是任务书/交接格式文案）
        assertFalse(task.contains("任务8 调研员8"))
        assertTrue(task.length < SpawnAgentsSpec.MAX_HANDOFF_TOTAL_CHARS + 4_000)
    }
}
