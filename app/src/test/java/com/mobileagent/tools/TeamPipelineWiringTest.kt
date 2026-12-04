package com.mobileagent.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 接线守卫（团队 v2 步 1）：确定性流水线必须真的接进 `spawn_agents` 执行链，
 * 不能只是"写了一个规划器但没人调用"（本仓库有过"单测全绿但生产没接线"的先例，AGENTS R5）。
 */
class TeamPipelineWiringTest {

    private fun source(rel: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/$rel"),
            File("app/src/main/java/com/mobileagent/$rel"),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到 $rel（工作目录=${File(".").absolutePath}）", found != null)
        return found!!.readText()
    }

    @Test
    fun spawnAgentsToolRoutesPipelineRequestsToPlanner() {
        val src = source("tools/SpawnAgentsTool.kt")
        assertTrue(
            "pipeline 参数必须交给 TeamPipelineSpec.parseRequest 解析",
            src.contains("TeamPipelineSpec.parseRequest(args, maxTasksNow)"),
        )
        assertTrue(
            "pipeline 模式的任务必须由规划器生成（结构由代码决定）",
            src.contains("TeamPipelineSpec.buildTasks(pipelineRequest, maxTasksNow)"),
        )
        assertTrue(
            "pipeline 模式必须用紧凑阶段报告（不含 transcript）",
            src.contains("TeamPipelineSpec.renderStageReport("),
        )
    }

    @Test
    fun spawnAgentsSchemaExposesPipelineAlongsideLegacyTasks() {
        val src = source("tools/SpawnAgentsTool.kt")
        assertTrue("schema 必须暴露 pipeline", src.contains("put(\"pipeline\""))
        assertTrue("schema 必须暴露 goal", src.contains("put(\"goal\""))
        assertTrue("schema 必须保留旧 tasks 路径", src.contains("\"tasks\",") && src.contains("Order matters"))
        assertFalse(
            "tasks 不能再是唯一必填（pipeline 模式没有 tasks）",
            src.contains("putJsonArray(\"required\") { add(JsonPrimitive(\"tasks\")) }"),
        )
    }

    @Test
    fun pipelineBranchStillGoesThroughRunGuardAuthorization() {
        val src = source("tools/SpawnAgentsTool.kt")
        val pipelineIndex = src.indexOf("TeamPipelineSpec.parseRequest")
        val authorizeIndex = src.indexOf("runGuard.authorize(\"subagent\", \"spawn_agents\")")
        assertTrue("必须保留服务端派发许可（子代理权限门禁）", authorizeIndex > 0)
        assertTrue(
            "先解析 pipeline、再申请许可，然后走同一套执行器（不能绕过 runGuard）",
            pipelineIndex in 0 until authorizeIndex,
        )
    }

    @Test
    fun legacyTasksPathStillUsesLegacyReport() {
        val src = source("tools/SpawnAgentsTool.kt")
        assertTrue(
            "旧 tasks 路径必须保留 SpawnAgentsSpec.renderReport（历史行为不变）",
            src.contains("SpawnAgentsSpec.renderReport("),
        )
    }
}
