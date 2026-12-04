package com.mobileagent.tools.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 云端长任务等待策略（2026-11-13 用户要求：超时没结果要能「继续等待 / 取消任务」）。
 *
 * 阈值/文案是纯逻辑，这里钉死：改回"静默等 25 分钟"测试必须变红。
 */
class CloudWaitPolicyTest {

    @Test
    fun `第一次询问在安静 60 秒后`() {
        val now = 1_000_000L
        assertFalse(CloudWaitPolicy.shouldAsk(now, now - 59_000, 0L, 0))
        assertTrue(CloudWaitPolicy.shouldAsk(now, now - 60_000, 0L, 0))
        assertTrue(CloudWaitPolicy.shouldAsk(now, now - 61_000, 0L, 0))
    }

    @Test
    fun `继续等待之后改为 3 分钟再问`() {
        val now = 1_000_000L
        assertEquals(CloudWaitPolicy.NEXT_QUIET_MS, CloudWaitPolicy.quietThresholdMs(1))
        assertFalse(CloudWaitPolicy.shouldAsk(now, now - 179_000, 0L, 1))
        assertTrue(CloudWaitPolicy.shouldAsk(now, now - 180_000, 0L, 1))
    }

    @Test
    fun `询问之后重新计时 不反复打断`() {
        val now = 1_000_000L
        // 刚问过（30 秒前），即使很久没进展也不该立刻再问
        assertFalse(CloudWaitPolicy.shouldAsk(now, now - 600_000, now - 30_000, 1))
        // 问过已超过 180 秒、之后也没有进展 → 该再问
        assertTrue(CloudWaitPolicy.shouldAsk(now, now - 600_000, now - 181_000, 1))
    }

    @Test
    fun `有进展后仍用已问过次数的间隔 不反复打断`() {
        val now = 1_000_000L
        // 已经问过（promptCount>0）说明用户知道在等：之后按 180 秒节奏，避免刚有进展就再弹
        assertFalse(CloudWaitPolicy.shouldAsk(now, now - 10_000, 0L, 2))
        assertFalse(CloudWaitPolicy.shouldAsk(now, now - 179_000, 0L, 2))
        assertTrue(CloudWaitPolicy.shouldAsk(now, now - 180_000, 0L, 2))
    }

    @Test
    fun `只有精确点取消才算取消`() {
        assertTrue(CloudWaitPolicy.isCancelAnswer(CloudWaitPolicy.OPTION_CANCEL))
        assertTrue(CloudWaitPolicy.isCancelAnswer("  ${CloudWaitPolicy.OPTION_CANCEL}  "))
        assertFalse(CloudWaitPolicy.isCancelAnswer(CloudWaitPolicy.OPTION_WAIT))
        assertFalse(CloudWaitPolicy.isCancelAnswer("继续等待，不要取消任务"))
        assertFalse(CloudWaitPolicy.isCancelAnswer(""))
    }

    @Test
    fun `询问文案说明原因和当前位置`() {
        val title = CloudWaitPolicy.questionTitle(125_000L, "正在反编译…")
        assertTrue("要说清等了多久", title.contains("2 分钟"))
        assertTrue("要说明可能原因", title.contains("任务量较大") || title.contains("服务端"))
        assertTrue("要告诉用户当前在哪一步", title.contains("正在反编译…"))
        assertTrue("要问是否继续", title.contains("要继续等待吗"))
    }

    @Test
    fun `等待不足一分钟也显示至少一分钟`() {
        val title = CloudWaitPolicy.questionTitle(5_000L, null)
        assertTrue(title.contains("1 分钟"))
    }

    // ---------- 2026-11-18 真机实测修正：排队豁免 ----------

    @Test
    fun `排队状态阈值放宽到 15 分钟`() {
        // 真机实测：单并发机器+前面有真实任务，排队 10 分钟正常；
        // 旧 3 分钟就弹「要继续等待吗」= 把正常等待误报成异常（还挂起轮询）
        val now = 1_000_000L
        // queued：5 分钟不问
        assertFalse(CloudWaitPolicy.shouldAsk(now, now - 5 * 60_000, 0, 0, isQueued = true))
        // queued：15 分钟要问（队列可能真堵死）
        assertTrue(CloudWaitPolicy.shouldAsk(now, now - 15 * 60_000, 0, 0, isQueued = true))
        // 非 queued：60 秒照旧要问
        assertTrue(CloudWaitPolicy.shouldAsk(now, now - 61_000, 0, 0, isQueued = false))
        // 兼容：不传 isQueued 的旧调用语义不变
        assertTrue(CloudWaitPolicy.shouldAsk(now, now - 61_000, 0, 0))
    }
}
