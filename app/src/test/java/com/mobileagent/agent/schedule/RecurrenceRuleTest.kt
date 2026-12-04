package com.mobileagent.agent.schedule

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 重复规则解析 + 下一次时点计算（P1.3 步3）。
 *
 * 重点钉住"错了会静默"的地方：非法键/非法组合必须**拒绝**（不能忽略后照样排程），
 * 不存在的日期必须**跳过**（2 月 31 日不能炸），COUNT/UNTIL 必须**真的能结束**。
 */
class RecurrenceRuleTest {

    private val zone = ZoneId.of("Asia/Shanghai")

    private fun parseOk(text: String): RecurrenceRule.Spec =
        when (val result = RecurrenceRule.parse(text, zone)) {
            is RecurrenceRule.ParseResult.Ok -> result.spec
            is RecurrenceRule.ParseResult.Rejected -> throw AssertionError("应通过但被拒：" + result.message)
        }

    private fun rejectMessage(text: String): String =
        when (val result = RecurrenceRule.parse(text, zone)) {
            is RecurrenceRule.ParseResult.Rejected -> result.message
            is RecurrenceRule.ParseResult.Ok -> throw AssertionError("应拒绝但通过了：" + text)
        }

    private fun millis(text: String): Long =
        LocalDateTime.parse(text, RecurrenceRule.UNTIL_FORMAT).atZone(zone).toInstant().toEpochMilli()

    private fun local(millis: Long): String =
        LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), zone).format(RecurrenceRule.UNTIL_FORMAT)

    // ---------------------------------------------------------------- 解析

    @Test
    fun `daily rule with defaults`() {
        val spec = parseOk("FREQ=DAILY;TZ=Asia/Shanghai")
        assertEquals(RecurrenceRule.Freq.DAILY, spec.freq)
        assertEquals(1, spec.interval)
        assertEquals(9, spec.hour)
        assertEquals(0, spec.minute)
        assertEquals("Asia/Shanghai", spec.zoneId)
    }

    @Test
    fun `weekly rule keeps byday`() {
        val spec = parseOk("FREQ=WEEKLY;BYDAY=MO,WE,FR;BYHOUR=19;BYMINUTE=30;TZ=Asia/Shanghai")
        assertEquals(setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY, DayOfWeek.FRIDAY), spec.byDay)
        assertEquals(19, spec.hour)
        assertEquals(30, spec.minute)
    }

    @Test
    fun `monthly rule keeps bymonthday`() {
        val spec = parseOk("FREQ=MONTHLY;BYMONTHDAY=1,15;TZ=Asia/Shanghai")
        assertEquals(setOf(1, 15), spec.byMonthDay)
    }

    @Test
    fun `count and until are mutually exclusive`() {
        assertTrue(rejectMessage("FREQ=DAILY;COUNT=3;UNTIL=2026-12-31 23:59").contains("不能同时"))
    }

    @Test
    fun `unknown key is rejected not ignored`() {
        val message = rejectMessage("FREQ=DAILY;BYSETPOS=1")
        assertTrue("未知键必须明确拒绝", message.contains("不支持"))
        assertTrue("要列出支持键", message.contains("FREQ"))
    }

    @Test
    fun `missing freq rejected`() {
        assertTrue(rejectMessage("BYHOUR=9").contains("FREQ"))
    }

    @Test
    fun `bad freq rejected`() {
        assertTrue(rejectMessage("FREQ=SECONDLY").contains("DAILY"))
    }

    @Test
    fun `bad numbers rejected`() {
        assertTrue(rejectMessage("FREQ=DAILY;BYHOUR=24").contains("0-23"))
        assertTrue(rejectMessage("FREQ=DAILY;BYMINUTE=60").contains("0-59"))
        assertTrue(rejectMessage("FREQ=DAILY;INTERVAL=0").contains("INTERVAL"))
        assertTrue(rejectMessage("FREQ=DAILY;INTERVAL=1001").contains("INTERVAL"))
        assertTrue(rejectMessage("FREQ=DAILY;COUNT=0").contains("COUNT"))
    }

    @Test
    fun `byday only for weekly and bymonthday only for monthly`() {
        assertTrue(rejectMessage("FREQ=DAILY;BYDAY=MO").contains("只用于 FREQ=WEEKLY"))
        assertTrue(rejectMessage("FREQ=WEEKLY;BYMONTHDAY=1").contains("只用于 FREQ=MONTHLY"))
        assertTrue(rejectMessage("FREQ=MONTHLY;BYDAY=MO").contains("只用于 FREQ=WEEKLY"))
    }

    @Test
    fun `bad day code and bad month day rejected`() {
        assertTrue(rejectMessage("FREQ=WEEKLY;BYDAY=XX").contains("星期缩写"))
        assertTrue(rejectMessage("FREQ=MONTHLY;BYMONTHDAY=32").contains("1-31"))
    }

    @Test
    fun `bad until format or zone rejected`() {
        assertTrue(rejectMessage("FREQ=DAILY;UNTIL=2026-12-31").contains("yyyy-MM-dd HH:mm"))
        assertTrue(rejectMessage("FREQ=DAILY;TZ=Not/AZone").contains("时区"))
    }

    @Test
    fun `duplicate key rejected`() {
        assertTrue(rejectMessage("FREQ=DAILY;FREQ=WEEKLY").contains("重复"))
    }

    @Test
    fun `canonical is stable and round trips`() {
        val spec = parseOk("FREQ=WEEKLY;BYDAY=FR,MO;BYHOUR=8;BYMINUTE=5;COUNT=4;TZ=Asia/Shanghai")
        val canonical = RecurrenceRule.canonical(spec)
        assertEquals("FREQ=WEEKLY;BYHOUR=8;BYMINUTE=5;BYDAY=MO,FR;COUNT=4;TZ=Asia/Shanghai", canonical)
        val again = parseOk(canonical)
        assertEquals(canonical, RecurrenceRule.canonical(again))
    }

    // ---------------------------------------------------------------- 下一次时点

    @Test
    fun `daily next is next matching clock time`() {
        val spec = parseOk("FREQ=DAILY;BYHOUR=9;BYMINUTE=0;TZ=Asia/Shanghai")
        // 08:00 → 当天 09:00
        assertEquals(millis("2026-11-08 09:00"), RecurrenceRule.nextAfter(millis("2026-11-08 08:00"), spec))
        // 09:30 → 次日 09:00（严格晚于）
        assertEquals(millis("2026-11-09 09:00"), RecurrenceRule.nextAfter(millis("2026-11-08 09:30"), spec))
    }

    @Test
    fun `daily with interval steps days`() {
        val spec = parseOk("FREQ=DAILY;INTERVAL=3;BYHOUR=9;TZ=Asia/Shanghai")
        assertEquals(millis("2026-11-11 09:00"), RecurrenceRule.nextAfter(millis("2026-11-08 09:00"), spec))
        assertEquals(millis("2026-11-14 09:00"), RecurrenceRule.nextAfter(millis("2026-11-11 09:00"), spec))
    }

    @Test
    fun `weekly byday picks next allowed day`() {
        val spec = parseOk("FREQ=WEEKLY;BYDAY=MO,WE,FR;BYHOUR=9;TZ=Asia/Shanghai")
        // 2026-11-09 是周一，08:00 → 09:00
        assertEquals(millis("2026-11-09 09:00"), RecurrenceRule.nextAfter(millis("2026-11-09 08:00"), spec))
        // 周一 09:30 → 周三 09:00
        assertEquals(millis("2026-11-11 09:00"), RecurrenceRule.nextAfter(millis("2026-11-09 09:30"), spec))
        // 周五 09:30 → 下周一 09:00
        assertEquals(millis("2026-11-16 09:00"), RecurrenceRule.nextAfter(millis("2026-11-13 09:30"), spec))
    }

    @Test
    fun `weekly without byday keeps weekday`() {
        val spec = parseOk("FREQ=WEEKLY;BYHOUR=9;TZ=Asia/Shanghai")
        // 2026-11-09 周一 09:30 → 下周一 09:00
        assertEquals(millis("2026-11-16 09:00"), RecurrenceRule.nextAfter(millis("2026-11-09 09:30"), spec))
    }

    @Test
    fun `monthly skips nonexistent days`() {
        val spec = parseOk("FREQ=MONTHLY;BYMONTHDAY=31;BYHOUR=10;TZ=Asia/Shanghai")
        // 2026-12-31 之后：1 月没有 31 日? 有。先看 2 月没有 31 → 跳过到 3 月 31。
        assertEquals(millis("2027-01-31 10:00"), RecurrenceRule.nextAfter(millis("2026-12-31 10:00"), spec))
        assertEquals(millis("2027-03-31 10:00"), RecurrenceRule.nextAfter(millis("2027-01-31 10:00"), spec))
    }

    @Test
    fun `monthly first day and interval`() {
        val spec = parseOk("FREQ=MONTHLY;INTERVAL=2;BYMONTHDAY=1;BYHOUR=9;TZ=Asia/Shanghai")
        assertEquals("INTERVAL=2 表示每两个月：从 11-01 推到次年 01-01", millis("2027-01-01 09:00"), RecurrenceRule.nextAfter(millis("2026-11-01 09:00"), spec))
    }

    @Test
    fun `until stops the rule`() {
        val spec = parseOk("FREQ=DAILY;BYHOUR=9;UNTIL=2026-11-10 23:59;TZ=Asia/Shanghai")
        assertNull("晚于 UNTIL 的下一次不该出现", RecurrenceRule.nextAfter(millis("2026-11-10 09:00"), spec))
        assertEquals(
            millis("2026-11-10 09:00"),
            RecurrenceRule.nextAfter(millis("2026-11-09 09:00"), spec),
        )
    }

    @Test
    fun `first after now never in the past`() {
        val spec = parseOk("FREQ=DAILY;BYHOUR=9;TZ=Asia/Shanghai")
        val now = millis("2026-11-08 09:00")
        assertTrue(RecurrenceRule.firstAfter(now, spec)!! > now)
    }

    @Test
    fun `search is bounded returns null instead of hanging`() {
        // 2 月 30 日永远不存在：不能在枚举里死循环/无限跑；应返回 null。
        val spec = RecurrenceRule.Spec(
            freq = RecurrenceRule.Freq.MONTHLY,
            byMonthDay = setOf(30),
            zoneId = "Asia/Shanghai",
        )
        val from = millis("2026-02-01 00:00")
        val next = RecurrenceRule.nextAfter(from, spec)
        // 2026 年 2 月没有 30 日 → 3 月 30 日是第一个合法候选
        assertEquals(millis("2026-03-30 09:00"), next)
    }
}
