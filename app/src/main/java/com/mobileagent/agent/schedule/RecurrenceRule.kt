package com.mobileagent.agent.schedule

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters

/**
 * 定时任务的**重复规则**（DSH `schedule` 的 rrule 子集，KAI 简化版；DSH 为 MIT）。
 *
 * ## 为什么是"精简 RRULE"而不是完整 RFC 5545
 *
 * KAI 的定时任务文件是给人看/手改的（`files/triggers/schedules.txt`），不是通用日历系统：
 * - 主流需求是"每天 9 点 / 每周一三五 / 每月 1 号"；
 * - 通用 RRULE 的 BYSETPOS/BYYEARDAY/BYWEEKNO 等组合对手机 Agent 没有实际场景，反而难校验；
 * - 所以只实现 **FREQ + INTERVAL + BYHOUR/BYMINUTE + BYDAY + BYMONTHDAY + COUNT/UNTIL + TZ**，
 *   其余键**明确拒绝**并给出可行动错误（不静默忽略——静默忽略会让用户以为规则生效了）。
 *
 * ## 与 DSH 对齐的语义
 *
 * - 规则是**有界**的：枚举最多向前找 [MAX_LOOKAHEAD_DAYS] 天，找不到就结束（返回 null）；
 * - COUNT 是"剩余触发次数"（每次触发减一，到 0 结束）；COUNT 与 UNTIL 互斥；
 * - UNTIL 是本地时间（含日期时间），候选时点晚于它则规则结束；
 * - 不存在的本地时点（如 2 月 31 日）跳过，不消耗 COUNT（与 DSH 一致）；
 * - 重复规则的下一次时点由**上一次时点**推进（不依赖进程内存），因此进程重启/漏跑后仍可续上；
 * - 时区：规则里显式 TZ（IANA），缺省用调用方给的设备时区；落盘时始终写 TZ，避免跨时区漂移。
 *
 * 纯逻辑（java.time），不依赖 Android，可直接单测。
 */
object RecurrenceRule {

    /** 支持的频率（KAI 只支持这三种；HOURLY/MINUTELY 对 Agent 场景无意义且易烧钱）。 */
    enum class Freq { DAILY, WEEKLY, MONTHLY }

    /**
     * 一条解析后的重复规则。
     *
     * @property hour 触发小时（0-23）
     * @property minute 触发分钟（0-59）
     * @property byDay WEEKLY 用：星期集合（空 = 取上一次时点的星期）
     * @property byMonthDay MONTHLY 用：几号集合（空 = 取上一次时点的日）
     * @property count 剩余触发次数（null = 不限）
     * @property untilMillis 本地 UNTIL 的毫秒时点（null = 不限）
     * @property zoneId 规则时区（IANA）
     */
    data class Spec(
        val freq: Freq,
        val interval: Int = 1,
        val hour: Int = 9,
        val minute: Int = 0,
        val byDay: Set<DayOfWeek> = emptySet(),
        val byMonthDay: Set<Int> = emptySet(),
        val count: Int? = null,
        val untilMillis: Long? = null,
        val zoneId: String = ZoneId.systemDefault().id,
    ) {
        fun zone(): ZoneId = runCatching { ZoneId.of(zoneId) }.getOrDefault(ZoneId.systemDefault())
    }

    sealed interface ParseResult {
        data class Ok(val spec: Spec, val canonical: String) : ParseResult
        data class Rejected(val message: String) : ParseResult
    }

    /** UNTIL 的输入格式（本地时间，与 schedules.txt 其余时间一致）。 */
    val UNTIL_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    /** BYDAY 的英文缩写（RFC5545 风格，模型/人手写都熟）。 */
    private val DAY_CODES: Map<String, DayOfWeek> = mapOf(
        "MO" to DayOfWeek.MONDAY,
        "TU" to DayOfWeek.TUESDAY,
        "WE" to DayOfWeek.WEDNESDAY,
        "TH" to DayOfWeek.THURSDAY,
        "FR" to DayOfWeek.FRIDAY,
        "SA" to DayOfWeek.SATURDAY,
        "SU" to DayOfWeek.SUNDAY,
    )

    /** 向前枚举上限：每天一次也能覆盖 3 年；找不到就判"永不再发生"（防死循环）。 */
    const val MAX_LOOKAHEAD_DAYS = 1_100L

    /**
     * 解析规则表达式（`FREQ=DAILY;BYHOUR=9;BYMINUTE=30;TZ=Asia/Shanghai`）。
     *
     * @param defaultZone 缺省时区（设备时区）；落盘 canonical 总带 TZ。
     */
    fun parse(text: String, defaultZone: ZoneId = ZoneId.systemDefault()): ParseResult {
        val raw = text.trim()
        if (raw.isEmpty()) return ParseResult.Rejected("重复规则为空：至少要有 FREQ=DAILY/WEEKLY/MONTHLY")
        val parts = raw.split(';').map { it.trim() }.filter { it.isNotEmpty() }
        val values = LinkedHashMap<String, String>()
        for (part in parts) {
            val eq = part.indexOf('=')
            if (eq <= 0 || eq == part.length - 1) {
                return ParseResult.Rejected("规则片段「$part」格式不对：应为 KEY=VALUE（如 FREQ=DAILY）")
            }
            val key = part.substring(0, eq).trim().uppercase()
            val value = part.substring(eq + 1).trim()
            if (!ALLOWED_KEYS.contains(key)) {
                return ParseResult.Rejected(
                    "不支持的规则键「$key」；KAI 只支持 " + ALLOWED_KEYS.joinToString("、"),
                )
            }
            if (values.put(key, value) != null) {
                return ParseResult.Rejected("规则键「$key」重复了；每个键只能写一次")
            }
        }
        val freqRaw = values["FREQ"]?.uppercase()
            ?: return ParseResult.Rejected("缺少 FREQ（DAILY / WEEKLY / MONTHLY）")
        val freq = runCatching { Freq.valueOf(freqRaw) }.getOrNull()
            ?: return ParseResult.Rejected("FREQ=$freqRaw 不支持；只能是 DAILY / WEEKLY / MONTHLY")
        val interval = values["INTERVAL"]?.let { rawValue ->
            rawValue.toIntOrNull()?.takeIf { it in 1..1000 }
                ?: return ParseResult.Rejected("INTERVAL 必须是 1-1000 的整数（每 N 次）")
        } ?: 1
        val hour = values["BYHOUR"]?.let { rawValue ->
            rawValue.toIntOrNull()?.takeIf { it in 0..23 }
                ?: return ParseResult.Rejected("BYHOUR 必须是 0-23 的整数")
        } ?: 9
        val minute = values["BYMINUTE"]?.let { rawValue ->
            rawValue.toIntOrNull()?.takeIf { it in 0..59 }
                ?: return ParseResult.Rejected("BYMINUTE 必须是 0-59 的整数")
        } ?: 0
        val byDay = values["BYDAY"]?.let { rawValue ->
            val days = LinkedHashSet<DayOfWeek>()
            rawValue.split(',').map { it.trim().uppercase() }.filter { it.isNotEmpty() }.forEach { code ->
                val day = DAY_CODES[code]
                    ?: return ParseResult.Rejected("BYDAY 只能是星期缩写（MO,TU,WE,TH,FR,SA,SU），发现「$code」")
                days.add(day)
            }
            if (days.isEmpty()) return ParseResult.Rejected("BYDAY 不能为空")
            days
        }.orEmpty()
        if (byDay.isNotEmpty() && freq != Freq.WEEKLY) {
            return ParseResult.Rejected("BYDAY 只用于 FREQ=WEEKLY；DAILY/MONTHLY 请去掉 BYDAY")
        }
        val byMonthDay = values["BYMONTHDAY"]?.let { rawValue ->
            val days = LinkedHashSet<Int>()
            rawValue.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { token ->
                val day = token.toIntOrNull()
                if (day == null || day !in 1..31) {
                    return ParseResult.Rejected("BYMONTHDAY 必须是 1-31 的整数，发现「$token」")
                }
                days.add(day)
            }
            if (days.isEmpty()) return ParseResult.Rejected("BYMONTHDAY 不能为空")
            days
        }.orEmpty()
        if (byMonthDay.isNotEmpty() && freq != Freq.MONTHLY) {
            return ParseResult.Rejected("BYMONTHDAY 只用于 FREQ=MONTHLY；其它频率请去掉它")
        }
        val count = values["COUNT"]?.let { rawValue ->
            rawValue.toIntOrNull()?.takeIf { it in 1..1000 }
                ?: return ParseResult.Rejected("COUNT 必须是 1-1000 的整数（总共触发次数）")
        }
        val untilText = values["UNTIL"]?.takeIf { it.isNotBlank() }
        val untilMillis = untilText?.let { rawUntil ->
            runCatching { LocalDateTime.parse(rawUntil, UNTIL_FORMAT) }.getOrNull()
                ?.atZone(defaultZone)?.toInstant()?.toEpochMilli()
                ?: return ParseResult.Rejected("UNTIL 格式应为「yyyy-MM-dd HH:mm」，例如 2026-12-31 23:59")
        }
        if (count != null && untilMillis != null) {
            return ParseResult.Rejected("COUNT 和 UNTIL 不能同时设置：选一个结束条件即可")
        }
        val zoneId = values["TZ"]?.let { rawZone ->
            val zone = runCatching { ZoneId.of(rawZone) }.getOrNull()
                ?: return ParseResult.Rejected("TZ 不是合法时区（例：Asia/Shanghai），发现「$rawZone」")
            zone.id
        } ?: defaultZone.id

        val spec = Spec(
            freq = freq,
            interval = interval,
            hour = hour,
            minute = minute,
            byDay = byDay,
            byMonthDay = byMonthDay,
            count = count,
            untilMillis = untilMillis,
            zoneId = zoneId,
        )
        return ParseResult.Ok(spec, canonical(spec))
    }

    /** 规则的可落盘表达式（含 TZ；键序固定，便于手改与测试）。 */
    fun canonical(spec: Spec): String = buildString {
        append("FREQ=").append(spec.freq.name)
        if (spec.interval != 1) append(";INTERVAL=").append(spec.interval)
        append(";BYHOUR=").append(spec.hour)
        append(";BYMINUTE=").append(spec.minute)
        if (spec.byDay.isNotEmpty()) {
            append(";BYDAY=").append(
                spec.byDay.sortedBy { it.value }.joinToString(",") { day ->
                    DAY_CODES.entries.first { it.value == day }.key
                },
            )
        }
        if (spec.byMonthDay.isNotEmpty()) {
            append(";BYMONTHDAY=").append(spec.byMonthDay.sorted().joinToString(","))
        }
        spec.count?.let { append(";COUNT=").append(it) }
        spec.untilMillis?.let {
            val text = LocalDateTime.ofInstant(Instant.ofEpochMilli(it), spec.zone()).format(UNTIL_FORMAT)
            append(";UNTIL=").append(text)
        }
        append(";TZ=").append(spec.zoneId)
    }

    /**
     * 计算**严格晚于** [afterMillis] 的第一个触发时点；规则结束（UNTIL 已过/找不到）返回 null。
     *
     * 注意：COUNT 不在这里递减（由调用方在触发后扣减并写回），这里只判断 UNTIL。
     */
    fun nextAfter(afterMillis: Long, spec: Spec): Long? {
        val zone = spec.zone()
        val after = ZonedDateTime.ofInstant(Instant.ofEpochMilli(afterMillis), zone)
        val candidate = when (spec.freq) {
            Freq.DAILY -> nextDaily(after, spec)
            Freq.WEEKLY -> nextWeekly(after, spec)
            Freq.MONTHLY -> nextMonthly(after, spec)
        } ?: return null
        val millis = candidate.toInstant().toEpochMilli()
        spec.untilMillis?.let { until -> if (millis > until) return null }
        return millis
    }

    // ------------------------------------------------------------------ 内部推进

    private fun nextDaily(after: ZonedDateTime, spec: Spec): ZonedDateTime? {
        val start = after.toLocalDate()
        for (step in 0 until MAX_LOOKAHEAD_DAYS.toInt()) {
            val day = if (step == 0) start else start.plusDays(step.toLong() * spec.interval)
            val candidate = atTime(day, spec, after.zone)
            if (candidate.isAfter(after)) return candidate
        }
        return null
    }

    private fun nextWeekly(after: ZonedDateTime, spec: Spec): ZonedDateTime? {
        val zone = after.zone
        val start = after.toLocalDate()
        for (step in 0 until MAX_LOOKAHEAD_DAYS.toInt()) {
            val day = start.plusDays(step.toLong())
            val weekdayOk = if (spec.byDay.isEmpty()) day.dayOfWeek == after.dayOfWeek else day.dayOfWeek in spec.byDay
            if (!weekdayOk) continue
            // INTERVAL 以"周"为单位：BYDAY 多值时只看落在第 N 个周周期的日期。
            val weeksSince = (day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).toEpochDay() -
                start.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).toEpochDay()) / 7L
            if (weeksSince % spec.interval != 0L) continue
            val candidate = atTime(day, spec, zone)
            if (candidate.isAfter(after)) return candidate
        }
        return null
    }

    private fun nextMonthly(after: ZonedDateTime, spec: Spec): ZonedDateTime? {
        val zone = after.zone
        val days = if (spec.byMonthDay.isEmpty()) setOf(after.dayOfMonth) else spec.byMonthDay
        val startMonth = after.toLocalDate().withDayOfMonth(1)
        val maxMonths = (MAX_LOOKAHEAD_DAYS / 28).toInt()
        for (step in 0..maxMonths) {
            val base = startMonth.plusMonths(step.toLong() * spec.interval)
            val length = base.lengthOfMonth()
            for (day in days.sorted()) {
                if (day > length) continue // 不存在的本地日期跳过（如 2 月 30 日），不消耗 COUNT
                val candidate = atTime(base.withDayOfMonth(day), spec, zone)
                if (candidate.isAfter(after)) return candidate
            }
        }
        return null
    }

    /** 组合日期 + 规则时间；DST 空洞由 java.time 按"向后顺延"解析（与 DSH 的"跳过不存在时点"略有差异，见设计文档）。 */
    private fun atTime(day: LocalDate, spec: Spec, zone: ZoneId): ZonedDateTime =
        ZonedDateTime.of(day, LocalTime.of(spec.hour, spec.minute), zone)

    /** 计算"从 now 开始的下一次"（首次创建/追赶漏跑时用；不消耗 COUNT）。 */
    fun firstAfter(nowMillis: Long, spec: Spec): Long? = nextAfter(nowMillis, spec)

    private val ALLOWED_KEYS = setOf(
        "FREQ", "INTERVAL", "BYHOUR", "BYMINUTE", "BYDAY", "BYMONTHDAY", "COUNT", "UNTIL", "TZ",
    )
}
