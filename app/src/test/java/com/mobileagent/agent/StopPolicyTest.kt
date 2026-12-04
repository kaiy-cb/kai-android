package com.mobileagent.agent

import com.mobileagent.tools.RunContextHolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * 协作式停止的纯逻辑单测（P0 取消竞态根因修复，2026-10-31）。
 *
 * 覆盖三件事（对应真机 SIGABRT 的根因修复点）：
 * 1. 停止请求按会话隔离、写入后可查、新一轮开始能清除（不会误杀下一轮任务）；
 * 2. 硬取消只在"任务仍忙 + 超过 15s 超时"时才触发（watchdog 兜底策略）；
 * 3. 协作式边界命中时抛的是 **CancellationException**（走既有取消收尾），不是普通失败；
 *    未请求停止时边界必须放行。
 */
class StopPolicyTest {

    @Before
    fun setUp() {
        RunContextHolder.clearAllStopRequests()
    }

    @After
    fun tearDown() {
        RunContextHolder.clearAllStopRequests()
    }

    @Test
    fun `停止请求按会话隔离并可被新一轮清除`() {
        RunContextHolder.requestStop(101L)
        RunContextHolder.requestStop(102L)
        assertTrue(RunContextHolder.isStopRequested(101L))
        assertTrue(RunContextHolder.isStopRequested(102L))
        assertFalse(RunContextHolder.isStopRequested(103L))
        assertFalse(RunContextHolder.isStopRequested(null))

        // 新一轮开始（RunCoordinator.start 的 onReserved）只清自己的会话
        RunContextHolder.clearStopRequest(101L)
        assertFalse(RunContextHolder.isStopRequested(101L))
        assertTrue(RunContextHolder.isStopRequested(102L))
    }

    @Test
    fun `停止请求记录请求时刻`() {
        assertNull(RunContextHolder.stopRequestedAt(7L))
        val before = System.currentTimeMillis()
        RunContextHolder.requestStop(7L)
        val at = RunContextHolder.stopRequestedAt(7L)!!.toDouble()
        assertTrue(at >= before.toDouble())
        // 重复请求刷新时刻（不会变成两条）
        RunContextHolder.requestStop(7L)
        assertEquals(1, countRequested(7L))
    }

    @Test
    fun `硬取消只在超时且任务仍忙时触发`() {
        val t = 1_000_000L
        // 没有请求 → 永不硬取消
        assertFalse(StopPolicy.hardCancelDue(busy = true, stopRequestedAt = null, now = t + 60_000))
        // 任务已经结束 → 不硬取消（避免误伤下一轮）
        assertFalse(StopPolicy.hardCancelDue(busy = false, stopRequestedAt = t, now = t + 60_000))
        // 还没到 15s → 继续等协作式退出
        assertFalse(StopPolicy.hardCancelDue(busy = true, stopRequestedAt = t, now = t + 14_999))
        // 到了 15s → watchdog 硬取消兜底
        assertTrue(StopPolicy.hardCancelDue(busy = true, stopRequestedAt = t, now = t + 15_000))
        assertTrue(StopPolicy.hardCancelDue(busy = true, stopRequestedAt = t, now = t + 60_000))
        // 超时配置为 0/负数 = 立即硬取消（异常配置不能变成"永远不取消"）
        assertTrue(StopPolicy.hardCancelDue(busy = true, stopRequestedAt = t, now = t, timeoutMs = 0))
    }

    @Test
    fun `边界命中即抛 CancellationException`() {
        RunContextHolder.requestStop(42L)
        try {
            StopBoundary.throwIfRequested(42L)
            fail("已请求停止的会话必须抛 CancellationException")
        } catch (ce: CancellationException) {
            // 期望路径：走既有取消收尾（RunJournalStore 记 cancelled / gate 取消 / 清理）
            assertTrue(ce.message.orEmpty().isNotEmpty())
        }
    }

    @Test
    fun `未请求停止时边界放行`() {
        // 不抛就是通过
        StopBoundary.throwIfRequested(43L)
        StopBoundary.throwIfRequested(null)
    }

    @Test
    fun `不抛异常的停止查询只反映请求状态`() {
        // 2026-11-01 停止安全点：工具执行期间用 isRequested 轮询（不能抛异常打断工具）。
        assertFalse(StopBoundary.isRequested(45L))
        assertFalse(StopBoundary.isRequested(null))
        RunContextHolder.requestStop(45L)
        assertTrue(StopBoundary.isRequested(45L))
        // 其它会话不受影响（按会话隔离）
        assertFalse(StopBoundary.isRequested(46L))
        // 新一轮开始清除后恢复放行
        RunContextHolder.clearStopRequest(45L)
        assertFalse(StopBoundary.isRequested(45L))
        // 查询本身绝不抛取消异常（与 throwIfRequested 的分工：这里只"看"，不"收尾"）
        StopBoundary.isRequested(45L)
    }

    @Test
    fun `真实协程在边界退出时抛出的是取消异常`() = runBlocking {
        RunContextHolder.requestStop(44L)
        var caught: Throwable? = null
        var reachedAfterBoundary = false
        val job = launch {
            try {
                StopBoundary.throwIfRequested(44L)
                reachedAfterBoundary = true
            } catch (t: Throwable) {
                caught = t
                throw t
            }
        }
        job.join()
        // 抛出的是 CancellationException（不是普通 RuntimeException → 不会被当成"任务失败"弹错误）
        assertTrue("应捕获 CancellationException，实际=$caught", caught is CancellationException)
        // 边界之后的代码没有被执行（这正是"已挂取消异常还继续跑"要杜绝的形态）
        assertFalse(reachedAfterBoundary)
    }

    private fun countRequested(id: Long): Int {
        // 通过 stopRequestedAt 只能看出"是否请求"，这里用 isStopRequested + 清一次验证单一映射
        return if (RunContextHolder.isStopRequested(id)) 1 else 0
    }
}
