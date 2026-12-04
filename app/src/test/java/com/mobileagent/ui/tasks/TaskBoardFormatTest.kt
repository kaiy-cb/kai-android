package com.mobileagent.ui.tasks

import org.junit.Assert.assertEquals
import org.junit.Test

class TaskBoardFormatTest {

    @Test
    fun elapsedUnderOneMinute() {
        assertEquals("0 秒", TaskBoardFormat.elapsed(0))
        assertEquals("12 秒", TaskBoardFormat.elapsed(12_900))
        assertEquals("59 秒", TaskBoardFormat.elapsed(59_999))
    }

    @Test
    fun elapsedMinutesAndHours() {
        assertEquals("1 分 0 秒", TaskBoardFormat.elapsed(60_000))
        assertEquals("3 分 20 秒", TaskBoardFormat.elapsed(200_000))
        assertEquals("1 时 2 分", TaskBoardFormat.elapsed(3_720_000))
    }

    @Test
    fun negativeElapsedIsClampedToZero() {
        assertEquals("0 秒", TaskBoardFormat.elapsed(-5_000))
    }

    @Test
    fun contextPercentBasic() {
        assertEquals(50, TaskBoardFormat.contextPercent(50_000, 100_000))
        assertEquals(0, TaskBoardFormat.contextPercent(0, 100_000))
    }

    @Test
    fun contextPercentUnknownWindowIsZero() {
        assertEquals(0, TaskBoardFormat.contextPercent(1234, 0))
        assertEquals(0, TaskBoardFormat.contextPercent(1234, -1))
    }

    @Test
    fun contextPercentDoesNotOverflowOrWrap() {
        // 真机踩过 Int 回绕：大 token 数乘 100 变负数 → 显示 -25%
        assertEquals(999, TaskBoardFormat.contextPercent(Int.MAX_VALUE, 1))
        assertEquals(100, TaskBoardFormat.contextPercent(100, 100))
    }
}
