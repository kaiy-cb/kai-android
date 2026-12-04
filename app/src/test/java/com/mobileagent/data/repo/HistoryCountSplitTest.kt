package com.mobileagent.data.repo

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 2026-11-04：历史统计口径拆分回归。
 *
 * 真实 bug：`droppedCount` 曾把"已被摘要覆盖"的条数也算成窗口裁剪 →
 * 会话压缩过一次后每轮开局都误判"历史被裁剪"，反复预压缩、反复重写摘要。
 */
class HistoryCountSplitTest {

    @Test
    fun summaryCoveredMessagesAreNotCountedAsWindowDropped() {
        // 100 条消息，其中 60 条已被摘要覆盖；剩下的 40 条全部放得进窗口。
        val (dropped, summarized) = splitHistoryCounts(
            totalMessages = 100,
            afterSummary = 40,
            windowed = 40,
            orphanStart = 0,
        )
        assertEquals("摘要覆盖不算窗口裁剪", 0, dropped)
        assertEquals("摘要覆盖单独统计", 60, summarized)
    }

    @Test
    fun windowDroppedStillCountedAfterSummary() {
        // 摘要后 40 条，窗口只放得下 25 条 → 窗口裁剪 15 条。
        val (dropped, summarized) = splitHistoryCounts(
            totalMessages = 100,
            afterSummary = 40,
            windowed = 25,
            orphanStart = 0,
        )
        assertEquals(15, dropped)
        assertEquals(60, summarized)
    }

    @Test
    fun orphanToolMessagesCountAsWindowDroppedAndNeverNegative() {
        val (dropped, summarized) = splitHistoryCounts(
            totalMessages = 10,
            afterSummary = 10,
            windowed = 10,
            orphanStart = 2,
        )
        assertEquals("开头孤儿 tool 仍算裁剪", 2, dropped)
        assertEquals(0, summarized)

        // 防御：调用方传入不合法计数时不能出现负数。
        val (d2, s2) = splitHistoryCounts(totalMessages = 5, afterSummary = 8, windowed = 9, orphanStart = 0)
        assertEquals(0, d2)
        assertEquals(0, s2)
    }
}
