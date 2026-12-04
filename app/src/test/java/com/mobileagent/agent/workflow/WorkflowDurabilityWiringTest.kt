package com.mobileagent.agent.workflow

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P1.3 步2 接线守卫：durable workflow 必须真的接到生产路径（删掉接线测试变红）。
 *
 * 本仓库有过"模块单测全绿但生产没接线"的先例；这里钉死三件事：
 * 1) spawn_agents 正常路径**边跑边写 journal**、收尾写 run_finished；
 * 2) spawn_agents 能用 `resume_run_id` 走续跑分支（从 journal 重建任务书）；
 * 3) 主循环把"上次没跑完"作为运行时快照事实告诉模型（否则模型永远不知道可以续跑）。
 */
class WorkflowDurabilityWiringTest {

    private fun source(relative: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/$relative"),
            File("app/src/main/java/com/mobileagent/$relative"),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到 $relative（工作目录=${File(".").absolutePath}）", found != null)
        return found!!.readText()
    }

    @Test
    fun `spawn_agents journals every step`() {
        val src = source("tools/SpawnAgentsTool.kt")
        assertTrue("必须在开跑前写 header（任务书快照）", src.contains("WorkflowJournalStore.start"))
        assertTrue("每步开始要写 step_started", src.contains("WorkflowJournalStore.stepStarted"))
        assertTrue("每步结束要写 step_finished", src.contains("WorkflowJournalStore.stepFinished"))
        assertTrue("收尾要写 run_finished", src.contains("WorkflowJournalStore.finish"))
        // journal 失败不能阻断团队执行：必须用 runCatching 兜底（否则磁盘异常会让整个工具失败）。
        assertTrue(
            "journal 的启停必须 runCatching 包裹（持久化失败不阻断执行）",
            Regex("runCatching \\{[\\s\\S]{0,2500}?WorkflowJournalStore\\.start").containsMatchIn(src),
        )
    }

    @Test
    fun `resume path exists and rebuilds tasks from journal`() {
        val src = source("tools/SpawnAgentsTool.kt")
        assertTrue("schema 必须暴露 resume_run_id", src.contains("resume_run_id"))
        assertTrue("必须有续跑分支", src.contains("resumeWorkflow("))
        assertTrue("续跑必须从 journal 读取运行记录", src.contains("WorkflowJournalStore.read(appContext, runId)"))
        assertTrue("续跑必须用 planResume 决定要跑哪些步", src.contains("WorkflowPlan.planResume"))
        assertTrue("已完成交接要复用", src.contains("reuseSummaries"))
        // 续跑分支必须在正常执行之前返回（否则会开始一遍全新的团队任务）。
        val resumeBranch = src.indexOf("resumeRunId.isNotEmpty()")
        val normalRun = src.indexOf("taskScope.async")
        assertTrue("续跑分支必须存在", resumeBranch > 0)
        assertTrue("续跑分支必须在正常执行之前", resumeBranch < normalRun)
    }

    @Test
    fun `main loop surfaces unfinished workflow to the model`() {
        val agentLoop = source("agent/AgentLoop.kt")
        assertTrue(
            "AgentLoop 必须把未完成工作流放进运行时快照事实",
            agentLoop.contains("WorkflowJournalStore") && agentLoop.contains("unfinishedNotice"),
        )
        val snapshot = source("agent/prompt/RuntimeContextSnapshot.kt")
        assertTrue("快照要渲染未完成团队任务", snapshot.contains("unfinishedWorkflow"))
        assertTrue("快照文案要说明团队任务", snapshot.contains("未完成团队任务"))
    }

    @Test
    fun `snapshot stays facts only`() {
        // 续跑提示属于"事实+可选行动"，不应写成命令式规则（R11：提示词不是强制力来源）。
        val snapshot = source("agent/prompt/RuntimeContextSnapshot.kt")
        assertFalse("快照不应包含大段约定/规则", snapshot.contains("## 必须"))
    }
}
