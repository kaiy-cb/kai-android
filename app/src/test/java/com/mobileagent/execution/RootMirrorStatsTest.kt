package com.mobileagent.execution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ROOT_MIRROR 统计的纯逻辑测试（JVM）。
 *
 * 真机验收看的就是这几个数：帧数、fps、首帧延迟、错误原因。
 * 时间全部由参数注入，保证测试稳定（不依赖机器快慢）。
 */
class RootMirrorStatsTest {

    @Test
    fun countsBytesAccessUnitsAndFrames() {
        val stats = RootMirrorStats()
        stats.start(nowMs = 0L, transport = "stdout")
        stats.onBytes(100)
        stats.onBytes(50)
        stats.onBytes(-5) // 负数必须忽略（防御性）
        repeat(3) { stats.onAccessUnit() }
        repeat(3) { stats.onSubmit() }
        stats.onFrame(nowMs = 100)
        stats.onFrame(nowMs = 200)
        stats.onFrame(nowMs = 300)

        val snapshot = stats.snapshot(nowMs = 300)
        assertEquals(150L, snapshot.bytesRead)
        assertEquals(3, snapshot.accessUnits)
        assertEquals(3, snapshot.framesSubmitted)
        assertEquals(3, snapshot.framesRendered)
        assertEquals("stdout", snapshot.transport)
        assertEquals(100L, snapshot.firstFrameAtMs)
        assertEquals(300L, snapshot.lastFrameAtMs)
        assertEquals(100L, snapshot.firstFrameLatencyMs)
    }

    @Test
    fun fpsIsComputedFromRecentFrames() {
        val stats = RootMirrorStats()
        stats.start(nowMs = 0L)
        // 100ms 一帧 → 10fps
        for (t in 0..900 step 100) stats.onFrame(nowMs = t.toLong())
        val snapshot = stats.snapshot(nowMs = 900)
        assertEquals(10f, snapshot.fps, 0.001f)
        assertEquals(10, snapshot.framesRendered)
    }

    @Test
    fun fpsIsZeroWithLessThanTwoFrames() {
        val stats = RootMirrorStats()
        stats.start(nowMs = 0L)
        stats.onFrame(nowMs = 500)
        assertEquals(0f, stats.snapshot(nowMs = 500).fps, 0.001f)
        assertEquals(500L, stats.snapshot(nowMs = 500).firstFrameLatencyMs)
        // 从没出过帧 → 首帧延迟 -1
        val empty = RootMirrorStats()
        empty.start(nowMs = 0L)
        assertEquals(-1L, empty.snapshot(nowMs = 0).firstFrameLatencyMs)
    }

    @Test
    fun fpsWindowDeadDropsOldFrames() {
        val stats = RootMirrorStats()
        stats.start(nowMs = 0L)
        stats.onFrame(nowMs = 0)
        stats.onFrame(nowMs = 100)
        // 5 秒后再取：两帧都不在 2 秒窗口内 → 当前 fps = 0（累计帧数仍然是 2）
        val snapshot = stats.snapshot(nowMs = 5_000)
        assertEquals(0f, snapshot.fps, 0.001f)
        assertEquals(2, snapshot.framesRendered)
    }

    @Test
    fun droppedAndErrorsAreCountedAndLastErrorKept() {
        val stats = RootMirrorStats()
        stats.start(nowMs = 0L)
        stats.onDropped()
        stats.onDropped()
        stats.onError("第一次失败")
        stats.onError("第二次失败")
        val snapshot = stats.snapshot(nowMs = 0)
        assertEquals(2, snapshot.droppedFrames)
        assertEquals(2, snapshot.errorCount)
        assertEquals("第二次失败", snapshot.lastError)
    }

    @Test
    fun stopRecordsStopTimeOnlyOnce() {
        val stats = RootMirrorStats()
        stats.start(nowMs = 0L)
        stats.onStop(nowMs = 1_000)
        stats.onStop(nowMs = 2_000)
        assertEquals(1_000L, stats.snapshot(nowMs = 2_000).stoppedAtMs)
    }

    @Test
    fun startResetsPreviousCounters() {
        val stats = RootMirrorStats()
        stats.start(nowMs = 0L, transport = "fifo")
        stats.onBytes(999)
        stats.onFrame(nowMs = 100)
        stats.onError("boom")
        stats.start(nowMs = 10_000, transport = "stdout")
        val snapshot = stats.snapshot(nowMs = 10_000)
        assertEquals(0L, snapshot.bytesRead)
        assertEquals(0, snapshot.framesRendered)
        assertEquals(0, snapshot.errorCount)
        assertNull(snapshot.lastError)
        assertEquals("stdout", snapshot.transport)
    }

    @Test
    fun renderContainsKeyFields() {
        val stats = RootMirrorStats()
        stats.start(nowMs = 0L, transport = "fifo")
        stats.onFrame(nowMs = 50)
        val text = stats.snapshot(nowMs = 50).render()
        assertTrue(text.contains("transport=fifo"))
        assertTrue(text.contains("帧"))
        assertTrue(text.contains("lastError"))
    }
}
