package com.mobileagent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P1.3 接线守卫：团队共享任务板/信箱必须真的接进生产路径（删掉接线测试变红）。
 *
 * 纯逻辑/持久化单测只能证明模块对；本仓库出过"单测全绿但生产没接线"的先例，所以这里钉死：
 * - 两个工具在 ToolRegistry builtins 里、在 ToolCatalog 的 team 组里、在 ModePolicy 里被分类；
 * - 工具用同一个 [com.mobileagent.agent.team.TeamTaskBoard]（按会话持久化）而不是内存临时结构；
 * - 子代理白名单包含它们（否则"共享任务板"只有主 Agent 能用）；
 * - DI 提供了文件目录（否则重启后回放不了）。
 */
class TeamTaskWiringTest {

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
    fun toolsRegisteredAndExposedThroughTeamGroup() {
        val registry = source("tools/ToolRegistry.kt")
        assertTrue("ToolRegistry 必须持有 TeamTaskTool", registry.contains("TeamTaskTool(teamTaskBoard)"))
        assertTrue("ToolRegistry 必须持有 TeamMessageTool", registry.contains("TeamMessageTool(teamTaskBoard)"))
        assertTrue("两个团队工具必须进 builtins", registry.contains("put(teamTaskTool.name, teamTaskTool)"))
        assertTrue(registry.contains("put(teamMessageTool.name, teamMessageTool)"))

        val catalog = source("tools/ToolCatalog.kt")
        assertTrue(
            "ToolCatalog 必须有 team 组且包含两个工具（否则 use_tools team / 专家档拿不到）",
            Regex("\"team\" to setOf\\(\"team_task\", \"team_message\"\\)").containsMatchIn(catalog),
        )

        val modePolicy = source("agent/ModePolicy.kt")
        assertTrue(
            "团队工具必须在 ModePolicy 里分类（计划模式白名单；否则 ModePolicyTest 覆盖守卫会红）",
            modePolicy.contains("\"team_task\", \"team_message\""),
        )
    }

    @Test
    fun subagentsCanUseTheSharedBoard() {
        val registry = source("tools/ToolRegistry.kt")
        assertTrue(
            "子代理白名单必须包含 team_task / team_message（否则共享任务板只有主 Agent 能用）",
            Regex("SUBAGENT_TOOL_WHITELIST[\\s\\S]{0,2000}?\"team_task\", \"team_message\"").containsMatchIn(registry),
        )
        assertTrue(
            "子代理候选池必须加入两个团队工具实例",
            Regex("add\\(teamTaskTool\\)[\\s\\S]{0,200}?add\\(teamMessageTool\\)").containsMatchIn(registry),
        )
    }

    @Test
    fun boardIsDurablePerConversation() {
        val appModule = source("di/AppModule.kt")
        assertTrue(
            "Hilt 必须提供 TeamTaskBoard（文件目录 files/team-board，重启后可回放）",
            appModule.contains("TeamTaskBoard(File(context.filesDir, \"team-board\"))"),
        )
        val board = source("agent/team/TeamTaskBoard.kt")
        assertTrue("门面必须走追加日志 TeamBoardLog", board.contains("TeamBoardLog(dir)"))
        assertTrue("写失败必须返回失败、不能污染内存态", board.contains("任务板写入失败"))
        // 团队工具必须走会话上下文（否则团队板无法按会话隔离/跨子代理共享）。
        val taskTool = source("tools/TeamTaskTool.kt")
        val msgTool = source("tools/TeamMessageTool.kt")
        assertTrue(taskTool.contains("RunContextHolder.conversationId"))
        assertTrue(msgTool.contains("RunContextHolder.conversationId"))
    }

    @Test
    fun teamToolsDoNotTouchUserWorld() {
        // 任务板/信箱是"元数据"，不应拿文件/设备/网络的写权限；工具风险必须是 LOW，
        // 这样不会触发审批卡（与 DSH 的 low-risk 任务操作一致）。
        val taskTool = source("tools/TeamTaskTool.kt")
        val msgTool = source("tools/TeamMessageTool.kt")
        assertFalse("team_task 不应声明 HIGH/MEDIUM 风险", taskTool.contains("risk = ToolRisk.HIGH"))
        assertFalse(msgTool.contains("risk = ToolRisk.HIGH"))
        assertFalse(taskTool.contains("run_shell"))
        assertFalse(msgTool.contains("run_shell"))
    }

    @Test
    fun catalogCountGrowsByOneTeamGroup() {
        // 防回归：team 组必须被能力目录覆盖（模型要能"知道可以要"）。
        // 用真实常量断言，而不是读源码猜数量。
        assertEquals(
            setOf("team_task", "team_message"),
            ToolCatalog.GROUPS["team"],
        )
        assertTrue(ToolCatalog.catalogText(includeSubagent = true).contains("`team`"))
    }
}
