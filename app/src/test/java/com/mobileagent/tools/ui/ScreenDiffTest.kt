package com.mobileagent.tools.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenDiffTest {

    @Test
    fun identicalFramesHaveNoChange() {
        val frame = IntArray(2048) { 128 }
        assertEquals(0, ScreenDiff.changedPercent(frame, frame.copyOf()))
    }

    @Test
    fun smallNoiseBelowThresholdIsIgnored() {
        val before = IntArray(2048) { 128 }
        val after = before.copyOf().also { it[0] = 128 + ScreenDiff.LUMA_DELTA }
        // 差 24 不算超过阈值（必须 > 24），所以仍是 0%
        assertEquals(0, ScreenDiff.changedPercent(before, after))
    }

    @Test
    fun changeAboveThresholdIsCounted() {
        val before = IntArray(2048) { 128 }
        val after = before.copyOf()
        // 2048 个点里改 21 个 → 1%（向下取整）
        for (i in 0 until 21) after[i] = 128 + ScreenDiff.LUMA_DELTA + 1
        assertEquals(1, ScreenDiff.changedPercent(before, after))
    }

    @Test
    fun fullScreenChangeIsHundredPercent() {
        val before = IntArray(2048) { 0 }
        val after = IntArray(2048) { 255 }
        assertEquals(100, ScreenDiff.changedPercent(before, after))
    }

    @Test
    fun sizeMismatchCountsAsFullChange() {
        assertEquals(100, ScreenDiff.changedPercent(IntArray(10) { 1 }, IntArray(20) { 1 }))
        assertEquals(100, ScreenDiff.changedPercent(IntArray(0), IntArray(0)))
    }

    @Test
    fun absurdlyLargeDiffDoesNotOverflow() {
        // 用最坏情况验证"减溢出"处理：Int.MAX_VALUE 与 Int.MIN_VALUE 的差会溢出
        val before = intArrayOf(Int.MAX_VALUE, 0, 0, 0, 0)
        val after = intArrayOf(Int.MIN_VALUE, 0, 0, 0, 0)
        assertEquals(20, ScreenDiff.changedPercent(before, after))
    }
}
