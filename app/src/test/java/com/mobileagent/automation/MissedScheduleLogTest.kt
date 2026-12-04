package com.mobileagent.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 错过的定时任务日志解析（供任务看板"最近错过"一栏展示）。
 * 日志由 ScheduleManager.reportMissed() 追加，最新在文件末尾。
 */
class MissedScheduleLogTest {

    @Test
    fun `latest lines come first and are made readable`() {
        val text = """
            2026-10-24 09:30 missed at=2026-10-24 08:00 conv=12 总结今天的日程
            2026-10-24 10:00 missed at=2026-10-24 09:00 conv=7 提醒我开会
        """.trimIndent()
        val lines = parseMissedLogLines(text, limit = 8)
        assertEquals(2, lines.size)
        assertTrue("最新一条在前", lines[0].contains("提醒我开会"))
        assertTrue("保留原定时间", lines[0].contains("原定"))
        assertTrue("保留会话 id", lines[0].contains("会话 7"))
    }

    @Test
    fun `limit only keeps the newest entries`() {
        val text = (1..10).joinToString("\n") { i ->
            "2026-10-24 10:0$i missed at=2026-10-24 09:0$i conv=$i 指令$i"
        }
        val lines = parseMissedLogLines(text, limit = 3)
        assertEquals(3, lines.size)
        assertTrue(lines[0].contains("指令10"))
        assertTrue(lines[2].contains("指令8"))
    }

    @Test
    fun `blank or zero limit returns empty`() {
        assertTrue(parseMissedLogLines("", limit = 5).isEmpty())
        assertTrue(parseMissedLogLines("\n\n", limit = 5).isEmpty())
        assertTrue(parseMissedLogLines("x", limit = 0).isEmpty())
    }
}
