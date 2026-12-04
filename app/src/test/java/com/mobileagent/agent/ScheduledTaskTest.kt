package com.mobileagent.agent

import com.mobileagent.agent.schedule.RecurrenceRule
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 定时任务的时间语义：解析要严（时间写错必须报出来而不是猜）、
 * 超期容忍窗口要准（手机重启回来不许炸出一堆旧任务）、删行即取消。
 */
class ScheduledTaskTest {

    private val utc = TimeZone.getTimeZone("UTC")

    @Test
    fun parsesValidLineWithExactInstant() {
        val parsed = ScheduledTask.parse("at 2026-10-16 09:00 -> 12 早上好，播报今天日程", utc)
        assertEquals(0, parsed.badLines.size)
        assertEquals(1, parsed.tasks.size)
        val task = parsed.tasks[0]
        // 2026-10-16T09:00:00Z
        assertEquals(1792141200000L, task.atMillis)
        assertEquals(12L, task.conversationId)
        assertEquals("早上好，播报今天日程", task.instruction)
    }

    @Test
    fun badLinesAreReported() {
        val parsed = ScheduledTask.parse(
            "10:00 -> 3 做事\n" +                    // 没写 at / 日期
                "at 2026-13-99 09:00 -> 3 做事\n" +   // 非法时间
                "at 2026-10-16 09:00 -> x 做事\n" +   // 会话 ID 不是数字
                "at 2026-10-16 09:00 -> 3\n" +        // 缺指令
                "at 2026-10-16 09:00 3 做事\n",       // 缺 ->
            utc,
        )
        assertEquals(0, parsed.tasks.size)
        assertEquals(5, parsed.badLines.size)
        assertTrue(parsed.badLines[0].contains("第 1 行"))
    }

    @Test
    fun fireWindowIsExactAndBounded() {
        val task = ScheduledTask.parse("at 2026-10-16 09:00 -> 1 x", utc).tasks[0]
        val at = task.atMillis
        assertFalse("还没到点不该触发", ScheduledTask.shouldFire(task, at - 1))
        assertTrue("到点触发", ScheduledTask.shouldFire(task, at))
        assertTrue("迟到 4 分钟仍补执行", ScheduledTask.shouldFire(task, at + 4 * 60_000))
        assertFalse("迟到 6 分钟不再补", ScheduledTask.shouldFire(task, at + 6 * 60_000))
        assertFalse("未来的任务不算过期", ScheduledTask.isTooOld(task, at - 1))
        assertTrue("过点太久视为过期", ScheduledTask.isTooOld(task, at + 6 * 60_000))
    }

    @Test
    fun removeLineOnlyRemovesThatLine() {
        val text = "# 注释\nat 2026-10-16 09:00 -> 1 甲\nat 2026-10-16 10:00 -> 1 乙\n"
        val after = ScheduledTask.removeLine(text, "at 2026-10-16 09:00 -> 1 甲")
        assertTrue(after.contains("# 注释"))
        assertFalse(after.contains("甲"))
        assertTrue(after.contains("乙"))
    }

    @Test
    fun formatRoundTrips() {
        val task = ScheduledTask.parse("at 2026-01-02 03:04 -> 1 x", utc).tasks[0]
        assertEquals("2026-01-02 03:04", ScheduledTask.format(task.atMillis, utc))
    }

    // ---------------------------------------------------------------- 重复任务（P1.3 步3）

    @Test
    fun parsesRecurringLineWithNextTimeAndRule() {
        val line = "rrule FREQ=DAILY;BYHOUR=9;BYMINUTE=0;TZ=UTC @ 2026-10-17 09:00 -> 12 每天总结"
        val parsed = ScheduledTask.parse(line, utc)
        assertEquals(0, parsed.badLines.size)
        val task = parsed.tasks[0]
        assertTrue(task.isRecurring)
        assertEquals(1792227600000L, task.atMillis) // 2026-10-17T09:00:00Z
        assertEquals(12L, task.conversationId)
        assertEquals("每天总结", task.instruction)
        assertTrue(RecurrenceRule.canonical(task.rule!!).contains("FREQ=DAILY"))
    }

    @Test
    fun badRecurringLinesAreReported() {
        val parsed = ScheduledTask.parse(
            "rrule FREQ=DAILY -> 3 缺 @ 时间\n" +                 // 缺 @
                "rrule FREQ=DAILY @ 2026-99-99 09:00 -> 3 做事\n", // 时间解析失败
            utc,
        )
        assertEquals(0, parsed.tasks.size)
        assertEquals(2, parsed.badLines.size)
        assertTrue(parsed.badLines[0].contains("格式"))
    }

    @Test
    fun recurringFireReschedulesInsteadOfRemoving() {
        val line = "rrule FREQ=DAILY;BYHOUR=9;BYMINUTE=0;TZ=UTC @ 2026-10-17 09:00 -> 12 每天总结"
        val task = ScheduledTask.parse(line, utc).tasks[0]
        val plan = ScheduledTask.afterFire(task, task.atMillis, utc)
        assertTrue(plan is ScheduledTask.FirePlan.Reschedule)
        val next = plan as ScheduledTask.FirePlan.Reschedule
        assertEquals(1792314000000L, next.nextAtMillis) // 2026-10-18T09:00:00Z
        assertTrue(next.newRaw.startsWith("rrule FREQ=DAILY"))
        assertTrue(next.newRaw.contains("@ 2026-10-18 09:00"))
        assertTrue(next.newRaw.contains("-> 12 每天总结"))
    }

    @Test
    fun recurringCountDecrementsAndEnds() {
        val line = "rrule FREQ=DAILY;BYHOUR=9;TZ=UTC;COUNT=2 @ 2026-10-17 09:00 -> 12 x"
        val task = ScheduledTask.parse(line, utc).tasks[0]
        val first = ScheduledTask.afterFire(task, task.atMillis, utc) as ScheduledTask.FirePlan.Reschedule
        // COUNT=2 → 本次触发后剩 1 次，新行 COUNT=1
        assertTrue(first.newRaw.contains("COUNT=1"))
        val secondTask = ScheduledTask.parse(first.newRaw, utc).tasks[0]
        val second = ScheduledTask.afterFire(secondTask, secondTask.atMillis, utc)
        assertTrue("COUNT 用完应删行结束", second is ScheduledTask.FirePlan.Remove)
        assertTrue((second as ScheduledTask.FirePlan.Remove).reason.contains("COUNT"))
    }

    @Test
    fun recurringUntilEnds() {
        val line = "rrule FREQ=DAILY;BYHOUR=9;TZ=UTC;UNTIL=2026-10-17 23:59 @ 2026-10-17 09:00 -> 12 x"
        val task = ScheduledTask.parse(line, utc).tasks[0]
        val plan = ScheduledTask.afterFire(task, task.atMillis, utc)
        assertTrue("UNTIL 之后无下一次 → 结束", plan is ScheduledTask.FirePlan.Remove)
    }

    @Test
    fun catchUpSkipsMissedOccurrences() {
        val line = "rrule FREQ=DAILY;BYHOUR=9;TZ=UTC @ 2026-10-17 09:00 -> 12 x"
        val task = ScheduledTask.parse(line, utc).tasks[0]
        // 手机 10-20 才回来：只补一次，然后直接推进到 10-21 09:00，不连续补 17/18/19/20。
        val now = 1792573200000L // 2026-10-21T09:00:00Z? 先不依赖精确：用 afterFire 结果断言 > now
        val plan = ScheduledTask.afterFire(task, now, utc, catchUp = true) as ScheduledTask.FirePlan.Reschedule
        assertTrue("补跑后下一次必须在 now 之后", plan.nextAtMillis > now)
        val nextLocal = ScheduledTask.format(plan.nextAtMillis, utc)
        assertTrue("不能补回到 10-17/18/19/20 的历史时点", nextLocal >= "2026-10-21 09:00")
    }

    @Test
    fun oneShotFireStillRemoves() {
        val task = ScheduledTask.parse("at 2026-10-16 09:00 -> 1 x", utc).tasks[0]
        val plan = ScheduledTask.afterFire(task, task.atMillis, utc)
        assertTrue("一次性任务旧语义不变", plan is ScheduledTask.FirePlan.Remove)
    }

    @Test
    fun replaceLineKeepsOtherLinesAndAppendsWhenMissing() {
        val text = "# 注释\nrrule OLD -> 1 甲\nat 2026-10-16 10:00 -> 1 乙\n"
        val replaced = ScheduledTask.replaceLine(text, "rrule OLD -> 1 甲", "rrule NEW -> 1 甲")
        assertTrue(replaced.contains("rrule NEW -> 1 甲"))
        assertTrue(replaced.contains("at 2026-10-16 10:00 -> 1 乙"))
        assertTrue(replaced.contains("# 注释"))
        val appended = ScheduledTask.replaceLine("at 2026-10-16 10:00 -> 1 乙\n", "missing", "rrule NEW -> 1 甲")
        assertTrue(appended.contains("rrule NEW -> 1 甲"))
        assertTrue(appended.contains("at 2026-10-16 10:00 -> 1 乙"))
    }

    @Test
    fun recurringFormatRoundTrips() {
        val line = "rrule FREQ=WEEKLY;BYDAY=MO,FR;BYHOUR=19;BYMINUTE=30;TZ=UTC @ 2026-10-19 19:30 -> 7 检查待办"
        val task = ScheduledTask.parse(line, utc).tasks[0]
        val plan = ScheduledTask.afterFire(task, task.atMillis, utc) as ScheduledTask.FirePlan.Reschedule
        val reparsed = ScheduledTask.parse(plan.newRaw, utc).tasks[0]
        assertTrue(reparsed.isRecurring)
        assertEquals("下一次应是周五 19:30", "2026-10-23 19:30", ScheduledTask.format(reparsed.atMillis, utc))
    }
}
