package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R4 复审修复的纯逻辑单测：
 * 1) 停止后不允许自动"重启"pending steer（只有 send-now 触发的取消除外）；
 * 2) FailureText 对"中文结构化总结 + 夹带原始 Key"的混合文本做兜底脱敏，且幂等。
 */
class R4RunStopPolicyTest {

    @Test
    fun `user stop must not auto start pending steer`() {
        assertFalse(RunStopPolicy.shouldStartSteerAfterCancel(wasCancelled = true, allowAfterCancel = false))
    }

    @Test
    fun `send-now cancellation may start the selected steer`() {
        assertTrue(RunStopPolicy.shouldStartSteerAfterCancel(wasCancelled = true, allowAfterCancel = true))
    }

    @Test
    fun `normal completion always continues`() {
        assertTrue(RunStopPolicy.shouldStartSteerAfterCancel(wasCancelled = false, allowAfterCancel = false))
        assertTrue(RunStopPolicy.shouldStartSteerAfterCancel(wasCancelled = false, allowAfterCancel = true))
    }

    // ---------------- FailureText 兜底脱敏（中文摘要 + 英文原文 Key） ----------------

    @Test
    fun `structured summary with leaked api key is redacted but keeps chinese`() {
        val mixed = "## 本轮未完成\n- 卡点：HTTP 401: Incorrect API key provided: sk-abcd1234efgh5678\n- 下一步：检查 Key"
        val safe = FailureText.localize(mixed)
        assertFalse("Key 片段不能出现在失败文案里", safe.contains("sk-abcd1234efgh5678"))
        assertTrue("中文结构要保留（不吞信息）", safe.contains("卡点"))
        assertTrue(safe.contains("本轮未完成"))
    }

    @Test
    fun `redaction is idempotent for already masked text`() {
        val masked = "卡点：HTTP 401: Incorrect API key provided: [已脱敏]"
        val once = FailureText.localize(masked)
        assertEquals(once, FailureText.localize(once))
    }

    @Test
    fun `pure chinese messages are unchanged`() {
        val raw = "网络中断，已生成的内容保留在上面。点「继续生成」从断点接着写。"
        assertEquals(raw, FailureText.localize(raw))
    }
}
