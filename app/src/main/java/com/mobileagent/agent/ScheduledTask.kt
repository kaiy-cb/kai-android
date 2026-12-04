package com.mobileagent.agent

import com.mobileagent.agent.schedule.RecurrenceRule
import java.io.File
import java.text.SimpleDateFormat
import java.time.ZoneId
import java.util.Date
import java.util.Locale

/**
 * 定时任务（P2-11）：到点把一段指令投递到指定会话执行（AlarmManager 精确闹钟）。
 *
 * 文件：`files/triggers/schedules.txt`，一行一条（`#` 注释）：
 *
 * 一次性（旧格式，语义不变）：
 * ```
 * at <yyyy-MM-dd HH:mm> -> <会话ID> <指令>
 * ```
 *
 * 重复（P1.3 步3，rrule 子集；`@` 后是**下一次**触发时点，每次触发后由客户端推进并写回）：
 * ```
 * rrule FREQ=DAILY;BYHOUR=9;BYMINUTE=0;TZ=Asia/Shanghai @ 2026-11-08 09:00 -> 12 每天总结日程
 * rrule FREQ=WEEKLY;BYDAY=MO,WE,FR;BYHOUR=19;BYMINUTE=30;TZ=Asia/Shanghai @ 2026-11-09 19:30 -> 12 检查待办
 * rrule FREQ=MONTHLY;BYMONTHDAY=1;BYHOUR=10;TZ=Asia/Shanghai;COUNT=6 @ 2026-12-01 10:00 -> 12 月初复盘
 * ```
 *
 * 语义：
 * - 一次性：到点触发一次，触发后从文件里删掉这一行（**旧行为，完全不变**）；
 * - 重复：到点触发一次，然后按规则推进到下一次并**原地改写这一行**；COUNT 减一，到 0 或 UNTIL 已过则删行（结束）；
 * - 用户删掉某行 = 取消该任务（闹钟到点时会先核对行还在不在，不在就什么都不做）；
 * - 过点太久（超过 [OVERDUE_ALLOWANCE_MS]）：一次性任务不再补执行并移除；**重复任务只补跑最近一次**
 *   （DSH 的 latest-only 追赶语义），跑完直接推进到下一个未来时点，不会连续炸出一堆旧任务。
 *
 * 纯逻辑（解析/超期判定/推进/删行/改写行）都在这里，单测直接覆盖；排闹钟与投递在服务层。
 */
object ScheduledTask {

    const val FILE = "triggers/schedules.txt"

    /** 到点后最多容忍多久才"补执行"（进程可能没在跑）。 */
    const val OVERDUE_ALLOWANCE_MS = 5 * 60_000L

    fun file(filesDir: File): File = File(filesDir, FILE)

    data class Task(
        val atMillis: Long,
        val conversationId: Long,
        val instruction: String,
        val raw: String,
        /** 非 null = 重复任务（一次性任务保持 null，旧行为不变）。 */
        val rule: RecurrenceRule.Spec? = null,
    ) {
        val isRecurring: Boolean get() = rule != null

        /** 该任务使用的时区：重复任务用规则时区；一次性任务用默认时区。 */
        fun zone(defaultZone: java.util.TimeZone): ZoneId =
            rule?.zone() ?: defaultZone.toZoneId()
    }

    data class Parsed(val tasks: List<Task>, val badLines: List<String>)

    /**
     * 到点后要做什么（纯逻辑，接收端照着执行）：
     * - [Remove]：一次性任务/规则结束 → 删行；
     * - [Reschedule]：重复任务 → 把行改写为 `newRaw`（含新的 @ 时点与递减后的 COUNT）。
     */
    sealed interface FirePlan {
        data class Remove(val reason: String) : FirePlan
        data class Reschedule(val nextAtMillis: Long, val newRaw: String) : FirePlan
    }

    /**
     * @param zone 解析用（测试注入固定时区）
     * @param now 计算"重复任务缺 @ 时的下一次"用；默认当前时间（测试可传固定值）
     */
    fun parse(
        text: String,
        zone: java.util.TimeZone = java.util.TimeZone.getDefault(),
        now: Long = System.currentTimeMillis(),
    ): Parsed {
        val tasks = ArrayList<Task>()
        val bad = ArrayList<String>()
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = zone }
        fmt.isLenient = false
        text.lineSequence().forEachIndexed { index, rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            val failure = "第 " + (index + 1) + " 行：" + line
            if (line.startsWith("rrule ", ignoreCase = true)) {
                parseRecurringLine(line, failure, tasks, bad, zone, fmt)
                return@forEachIndexed
            }
            val arrow = line.indexOf("->")
            if (arrow < 0) {
                bad.add(failure + "（缺少 ->，格式：at yyyy-MM-dd HH:mm -> 会话ID 指令）")
                return@forEachIndexed
            }
            val left = line.substring(0, arrow).trim()
            val right = line.substring(arrow + 2).trim()
            val leftTokens = left.split(Regex("\\s+"))
            if (leftTokens.size < 3 || !leftTokens[0].equals("at", ignoreCase = true)) {
                bad.add(failure + "（要以 at yyyy-MM-dd HH:mm 开头）")
                return@forEachIndexed
            }
            val timeText = leftTokens[1] + " " + leftTokens[2]
            val parsedAt = runCatching { fmt.parse(timeText)?.time }.getOrNull()
            if (parsedAt == null) {
                bad.add(failure + "（时间要写成 yyyy-MM-dd HH:mm，例如 2026-10-16 09:00）")
                return@forEachIndexed
            }
            val parsed = parseRight(right, failure, bad) ?: return@forEachIndexed
            tasks.add(
                Task(
                    atMillis = parsedAt,
                    conversationId = parsed.first,
                    instruction = parsed.second,
                    raw = line,
                ),
            )
        }
        return Parsed(tasks, bad)
    }

    private fun parseRecurringLine(
        line: String,
        failure: String,
        tasks: MutableList<Task>,
        bad: MutableList<String>,
        zone: java.util.TimeZone,
        fmt: SimpleDateFormat,
    ) {
        // 格式：rrule <expr> @ <yyyy-MM-dd HH:mm> -> <会话ID> <指令>
        val body = line.substringAfter("rrule ", "").trim()
        val atMark = body.lastIndexOf(" @ ")
        if (atMark <= 0) {
            bad.add(failure + "（重复任务格式：rrule FREQ=…  @ yyyy-MM-dd HH:mm -> 会话ID 指令）")
            return
        }
        val expr = body.substring(0, atMark).trim()
        val rest = body.substring(atMark + 3).trim()
        val arrow = rest.indexOf("->")
        if (arrow < 0) {
            bad.add(failure + "（缺少 ->，格式：rrule FREQ=… @ yyyy-MM-dd HH:mm -> 会话ID 指令）")
            return
        }
        val timeText = rest.substring(0, arrow).trim()
        val atMillis = runCatching { fmt.parse(timeText)?.time }.getOrNull()
        if (atMillis == null) {
            bad.add(failure + "（@ 后面要写下一次触发时间 yyyy-MM-dd HH:mm）")
            return
        }
        val parsedRight = parseRight(rest.substring(arrow + 2).trim(), failure, bad) ?: return
        when (val rule = RecurrenceRule.parse(expr, zone.toZoneId())) {
            is RecurrenceRule.ParseResult.Rejected -> {
                bad.add(failure + "（" + rule.message + "）")
                return
            }
            is RecurrenceRule.ParseResult.Ok -> tasks.add(
                Task(
                    atMillis = atMillis,
                    conversationId = parsedRight.first,
                    instruction = parsedRight.second,
                    raw = line,
                    rule = rule.spec,
                ),
            )
        }
    }

    /** 解析 `->` 后面的「会话ID 指令」；失败写入 bad 并返回 null。 */
    private fun parseRight(
        right: String,
        failure: String,
        bad: MutableList<String>,
    ): Pair<Long, String>? {
        val rightTokens = right.split(Regex("\\s+"), limit = 2)
        val conversationId = rightTokens.getOrNull(0)?.toLongOrNull()
        val instruction = rightTokens.getOrNull(1)?.trim().orEmpty()
        if (conversationId == null || conversationId <= 0L) {
            bad.add(failure + "（-> 后面要先写会话 ID，再写指令）")
            return null
        }
        if (instruction.isEmpty()) {
            bad.add(failure + "（缺少要执行的指令）")
            return null
        }
        return conversationId to instruction
    }

    /** 该不该现在（[now]）执行：到点且还没过太多。 */
    fun shouldFire(task: Task, now: Long): Boolean =
        now >= task.atMillis && now - task.atMillis <= OVERDUE_ALLOWANCE_MS

    /** 是否已经过点太久（一次性任务不再补执行；重复任务见 [afterFire] 的 catchUp 参数）。 */
    fun isTooOld(task: Task, now: Long): Boolean = now - task.atMillis > OVERDUE_ALLOWANCE_MS

    /**
     * 触发之后的动作（纯逻辑）：
     * - 一次性任务：删行（旧语义）；
     * - 重复任务：算下一次；COUNT 递减（到 0 删行）；UNTIL 已过删行。
     *
     * @param catchUp true = 这次是"过点太久后的补跑"，下一次要从 [now] 往后算（跳过所有漏跑），
     *                避免连续补跑历史时点；false = 正常到点，从原定时刻 [Task.atMillis] 往后算。
     */
    fun afterFire(
        task: Task,
        now: Long,
        defaultZone: java.util.TimeZone = java.util.TimeZone.getDefault(),
        catchUp: Boolean = false,
    ): FirePlan {
        val rule = task.rule ?: return FirePlan.Remove("一次性任务")
        val zone = task.zone(defaultZone)
        val base = if (catchUp) now else task.atMillis
        val next = RecurrenceRule.nextAfter(base, rule)
            ?: return FirePlan.Remove("重复规则结束（UNTIL 已到）")
        val remaining = rule.count?.minus(1)
        if (remaining != null && remaining <= 0) {
            return FirePlan.Remove("重复规则结束（COUNT 已用完）")
        }
        val nextRule = if (remaining != null) rule.copy(count = remaining) else rule
        return FirePlan.Reschedule(
            nextAtMillis = next,
            newRaw = formatRecurringLine(nextRule, next, task.conversationId, task.instruction, zone),
        )
    }

    /** 生成重复任务行（canonical：规则带 TZ、@ 后是下一次触发时点）。 */
    fun formatRecurringLine(
        rule: RecurrenceRule.Spec,
        nextAtMillis: Long,
        conversationId: Long,
        instruction: String,
        zone: ZoneId = rule.zone(),
    ): String {
        val time = format(nextAtMillis, java.util.TimeZone.getTimeZone(zone))
        return "rrule " + RecurrenceRule.canonical(rule) + " @ " + time + " -> " + conversationId + " " + instruction
    }

    /** 从文件内容里删掉一行（按原文匹配）；其余行原样保留。 */
    fun removeLine(text: String, raw: String): String =
        text.lineSequence()
            .filterNot { it.trim() == raw.trim() }
            .joinToString("\n")

    /** 把一行替换成新行（按原文匹配；找不到就追加到末尾，保证任务不丢）。 */
    fun replaceLine(text: String, raw: String, newRaw: String): String {
        val lines = text.lineSequence().toMutableList()
        val index = lines.indexOfFirst { it.trim() == raw.trim() }
        if (index >= 0) {
            lines[index] = newRaw
            return lines.joinToString("\n")
        }
        val base = text.trimEnd('\n')
        return if (base.isEmpty()) newRaw else base + "\n" + newRaw
    }

    /** 给提示词/日志用的格式说明。 */
    val FORMAT_HELP = "一次性：at <yyyy-MM-dd HH:mm> -> <会话ID> <指令>；" +
        "重复：rrule FREQ=DAILY|WEEKLY|MONTHLY[;INTERVAL=…][;BYHOUR=…][;BYMINUTE=…][;BYDAY=MO,WE]" +
        "[;BYMONTHDAY=1,15][;COUNT=n|;UNTIL=yyyy-MM-dd HH:mm][;TZ=Asia/Shanghai] " +
        "@ <下一次 yyyy-MM-dd HH:mm> -> <会话ID> <指令>"

    /** 展示用：把毫秒转回「yyyy-MM-dd HH:mm」。 */
    fun format(atMillis: Long, zone: java.util.TimeZone = java.util.TimeZone.getDefault()): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = zone }.format(Date(atMillis))
}
