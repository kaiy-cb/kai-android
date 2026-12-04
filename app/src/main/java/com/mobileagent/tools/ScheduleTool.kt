package com.mobileagent.tools

import com.mobileagent.agent.ScheduledTask
import com.mobileagent.agent.schedule.RecurrenceRule
import com.mobileagent.automation.AutomationStore
import com.mobileagent.service.ScheduleManager
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 定时任务工具（DSH `schedule` 的 KAI 版；DSH 为 MIT，见 docs/DESIGN-SCHEDULE-RRULE.md）。
 *
 * 为什么需要它：KAI 的定时任务过去只能由用户手改 `files/triggers/schedules.txt` 或 debug 命令创建，
 * 模型无法"每天 9 点提醒我"；本工具把"创建一次性/重复任务、查看、取消"变成模型可调用能力，
 * 真正的排程/触发/推进仍在 [ScheduleManager] + [com.mobileagent.service.TaskAlarmReceiver]。
 *
 * 设计取舍：
 * - **一个工具三个 action**（create/list/cancel）：省 schema token，弱模型也只需记一个名字；
 * - 创建重复任务必须给 `rrule` 表达式（KAI 只支持 FREQ=DAILY/WEEKLY/MONTHLY 等有限键，见 [RecurrenceRule]），
 *   非法规则会返回**逐条原因**（不是一句"失败"）；
 * - 工具风险 MEDIUM：会创建"未来自动跑 Agent"的任务（可能花 token），首次使用走审批；用户批准后可记住。
 * - 只写本地调度文件，不联网、不碰用户文件。
 */
class ScheduleTool(
    private val scheduleManager: ScheduleManager,
    private val automationStore: AutomationStore,
) : AgentTool {

    override val name = "schedule"

    override val description =
        "定时任务：到点把指令发进会话执行（和用户手打一样走完整 Agent 流程）。" +
            "action=create 建任务（一次性给 at，重复给 rrule）；action=list 看现有任务；action=cancel 按原文取消。" +
            "重复规则只支持 FREQ=DAILY|WEEKLY|MONTHLY，可选 INTERVAL/BYHOUR/BYMINUTE/BYDAY(每周)/BYMONTHDAY(每月)/COUNT/UNTIL/TZ。" +
            "例：FREQ=DAILY;BYHOUR=9;BYMINUTE=0;TZ=Asia/Shanghai。"

    override val parameters = schemaObject(
        properties = mapOf(
            "action" to prop("string", enumValues = listOf("create", "list", "cancel")),
            "instruction" to prop("string"),
            "at" to prop("string"),
            "rrule" to prop("string"),
            "conversation_id" to prop("integer"),
            "raw" to prop("string"),
        ),
        required = listOf("action"),
    )

    override val risk = ToolRisk.MEDIUM

    override suspend fun execute(args: JsonObject): ToolResult {
        return when (val action = (args["action"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()) {
            "create" -> create(args)
            "list" -> list()
            "cancel" -> cancel(args)
            null, "" -> ToolResult.error("缺少 action 参数（create / list / cancel）。")
            else -> ToolResult.error("未知 action「$action」，可用：create / list / cancel。")
        }
    }

    private suspend fun create(args: JsonObject): ToolResult {
        val instruction = (args["instruction"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (instruction.isEmpty()) {
            return ToolResult.error("create 需要 instruction（到点要执行的指令）。")
        }
        if (instruction.length > MAX_INSTRUCTION) {
            return ToolResult.error("instruction 过长（最多 $MAX_INSTRUCTION 字符）。")
        }
        val conversationId = (args["conversation_id"] as? JsonPrimitive)?.contentOrNull?.trim()?.toLongOrNull()
            ?: RunContextHolder.conversationId
            ?: return ToolResult.error("当前不在会话中：请指定 conversation_id 或先打开一个会话。")
        if (conversationId <= 0L) return ToolResult.error("conversation_id 非法。")

        val ruleText = (args["rrule"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (ruleText.isNotEmpty()) {
            // 先解析拿可行动错误（appendRecurring 内部再解析一次，保证落盘 canonical 一致）。
            val parsed = when (val rule = RecurrenceRule.parse(ruleText, ZoneId.systemDefault())) {
                is RecurrenceRule.ParseResult.Rejected -> return ToolResult.error("重复规则不合法：" + rule.message)
                is RecurrenceRule.ParseResult.Ok -> rule.spec
            }
            val next = RecurrenceRule.nextAfter(System.currentTimeMillis(), parsed)
                ?: return ToolResult.error("重复规则不会再有下一次触发（UNTIL 已过）；请检查 UNTIL 或改用一次性 at。")
            val line = scheduleManager.appendRecurring(
                ruleExpression = RecurrenceRule.canonical(parsed),
                conversationId = conversationId,
                instruction = instruction,
            ) ?: return ToolResult.error("写入定时任务失败（磁盘不可用），本次未创建。")
            runCatching { scheduleManager.reschedule() }
            return ToolResult.ok(
                "已创建重复定时任务：下一次 " + ScheduledTask.format(next) +
                    "（规则 " + RecurrenceRule.canonical(parsed) + "）。" +
                    "可用 schedule action=list 查看/核对。",
            )
        }

        val atText = (args["at"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (atText.isEmpty()) {
            return ToolResult.error("create 需要 at（一次性时间 yyyy-MM-dd HH:mm）或 rrule（重复规则）。")
        }
        val atMillis = parseLocalTime(atText)
            ?: return ToolResult.error("at 格式应为「yyyy-MM-dd HH:mm」，例如 2026-11-08 09:00。")
        if (atMillis <= System.currentTimeMillis()) {
            return ToolResult.error("at 必须是未来时间（现在已过：" + ScheduledTask.format(atMillis) + "）。")
        }
        scheduleManager.append(atMillis, conversationId, instruction)
        runCatching { scheduleManager.reschedule() }
        return ToolResult.ok("已创建一次性定时任务：" + ScheduledTask.format(atMillis) + "。")
    }

    private suspend fun list(): ToolResult {
        val snapshot = runCatching { automationStore.load() }.getOrNull()
            ?: return ToolResult.error("读取定时任务失败，请稍后重试。")
        if (snapshot.schedules.isEmpty()) {
            return ToolResult.ok("当前没有定时任务。用 schedule action=create 创建（一次性给 at，重复给 rrule）。")
        }
        val sb = StringBuilder("定时任务（").append(snapshot.schedules.size).append(" 条）：")
        snapshot.schedules.take(MAX_LIST).forEach { task ->
            sb.append('\n').append("- ").append(ScheduledTask.format(task.atMillis))
            if (task.isRecurring) sb.append("（重复 ").append(RecurrenceRule.canonical(task.rule!!)).append("）")
            sb.append("：").append(task.instruction.take(120))
            sb.append("\n  原文：").append(task.raw.take(300))
        }
        if (snapshot.schedules.size > MAX_LIST) {
            sb.append("\n…还有 ").append(snapshot.schedules.size - MAX_LIST).append(" 条未列出")
        }
        if (snapshot.scheduleBad.isNotEmpty()) {
            sb.append("\n有 ").append(snapshot.scheduleBad.size).append(" 行格式不对（未生效，需要修正文件）。")
        }
        sb.append("\n取消：schedule action=cancel raw=\"<上面原文>\"。")
        return ToolResult.ok(sb.toString())
    }

    private suspend fun cancel(args: JsonObject): ToolResult {
        val raw = (args["raw"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (raw.isEmpty()) return ToolResult.error("cancel 需要 raw（schedule action=list 里的原文）。")
        val ok = runCatching { scheduleManager.cancel(raw) }.getOrDefault(false)
        if (!ok) return ToolResult.error("没有找到这条定时任务（可能已触发/已取消）。请先 schedule action=list 核对原文。")
        runCatching { scheduleManager.reschedule() }
        return ToolResult.ok("已取消定时任务。")
    }

    private fun parseLocalTime(text: String): Long? = runCatching {
        LocalDateTime.parse(text, TIME_FORMAT).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }.getOrNull()

    private companion object {
        val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        const val MAX_INSTRUCTION = 500
        const val MAX_LIST = 20
    }
}
