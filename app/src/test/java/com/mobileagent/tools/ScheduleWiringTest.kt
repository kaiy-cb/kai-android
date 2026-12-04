package com.mobileagent.tools

import com.mobileagent.agent.ModePolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P1.3 步3 接线守卫：重复定时任务必须真的接进"模型可用 + 到点触发 + 推进下一次"的链路。
 *
 * 本仓库踩过"单测全绿但生产没接线"的坑；这里钉死：
 * 1) `schedule` 工具在 ToolCatalog / ToolRegistry / ModePolicy 里都有；
 * 2) 排程层能写重复行（appendRecurring），接收端触发后**改写行**而不是删行，并重排闹钟；
 * 3) 一次性任务仍走旧路径（删行），避免回归；
 * 4) 工具风险 MEDIUM（会创建未来自动运行的任务，需要审批）。
 */
class ScheduleWiringTest {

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
    fun scheduleToolIsRegisteredAndClassified() {
        val catalog = source("tools/ToolCatalog.kt")
        assertTrue(
            "ToolCatalog 必须有 schedule 组（否则 use_tools/专家档拿不到）",
            Regex("\"schedule\" to setOf\\(\"schedule\"\\)").containsMatchIn(catalog),
        )
        val registry = source("tools/ToolRegistry.kt")
        assertTrue("ToolRegistry 必须实例化 ScheduleTool", registry.contains("ScheduleTool(scheduleManager, automationStore)"))
        assertTrue("schedule 必须进 builtins", registry.contains("put(scheduleTool.name, scheduleTool)"))
        assertNotNull(
            "计划模式必须拒绝 schedule（创建的是未来自动运行的 Agent 任务）",
            ModePolicy.planModeBlockedTool("schedule", "{}"),
        )
        assertFalse("schedule 不应在计划模式只读白名单", "schedule" in ModePolicy.PLAN_READ_ONLY_TOOLS)
    }

    @Test
    fun scheduleToolIsMediumRisk() {
        val tool = source("tools/ScheduleTool.kt")
        assertTrue("定时任务会创建未来自动运行的任务，必须 MEDIUM 风险（走审批）", tool.contains("override val risk = ToolRisk.MEDIUM"))
        assertTrue("工具必须支持 create/list/cancel 三个动作", tool.contains("\"create\", \"list\", \"cancel\""))
        assertTrue("创建重复任务必须解析 rrule", tool.contains("RecurrenceRule.parse"))
    }

    @Test
    fun recurringTasksAreAdvancedNotDropped() {
        val manager = source("service/ScheduleManager.kt")
        assertTrue("排程层必须能写重复行", manager.contains("appendRecurring"))
        assertTrue("过期的重复任务必须补跑而不是移除", manager.contains("catchUp = true"))
        val receiver = source("service/TaskAlarmReceiver.kt")
        assertTrue("接收端必须调用 afterFire 决定删行还是推进", receiver.contains("ScheduledTask.afterFire"))
        assertTrue("重复任务必须改写行", receiver.contains("replaceScheduleLine"))
        assertTrue("改写后必须重排闹钟", receiver.contains("scheduleManager.reschedule()"))
        // 一次性任务仍要保留旧行为：afterFire 对 rule==null 返回 Remove（由 ScheduledTaskTest 钉住语义）。
        assertTrue("接收端仍保留删除路径", receiver.contains("removeScheduleLine"))
    }

    @Test
    fun recurringLineFormatIsHumanEditable() {
        val scheduled = source("agent/ScheduledTask.kt")
        assertTrue("文件格式要可手改：rrule … @ … -> 会话ID 指令", scheduled.contains("rrule "))
        assertTrue("规则表达式落盘必须带 TZ（跨时区不漂移）", scheduled.contains("RecurrenceRule.canonical"))
        assertTrue("提示词/日志用的格式说明要提到 rrule", scheduled.contains("FORMAT_HELP"))
        val rule = source("agent/schedule/RecurrenceRule.kt")
        assertTrue("只支持有界子集：DAILY/WEEKLY/MONTHLY", rule.contains("enum class Freq"))
        assertTrue("未知键必须拒绝", rule.contains("不支持的规则键"))
        assertTrue("枚举必须有上限（防死循环）", rule.contains("MAX_LOOKAHEAD_DAYS"))
    }
}
