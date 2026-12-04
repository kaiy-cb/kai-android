package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave2-B 失败文案本地化 + 通知栏停止收尾判定的纯逻辑单测。
 *
 * 目标：供应商返回的英文 4xx/5xx/超时/断网等，进聊天记录前就变成
 * 「中文原因 + 具体动作」；已是中文的提示原样保留；密钥片段必须脱敏。
 */
class FailureTextTest {

    @Test
    fun `401 becomes actionable chinese and never echoes the api key`() {
        val raw = "HTTP 401: Incorrect API key provided: sk-test-1234567890"
        val text = FailureText.localize(raw)
        assertTrue("应提示鉴权/Key", text.contains("鉴权") || text.contains("API Key"))
        assertTrue("应告诉用户去检查 API Key", text.contains("API Key"))
        assertTrue("应给出具体入口", text.contains("模型与渠道"))
        assertFalse("不能把 key 回显到聊天/DB", text.contains("sk-test"))
        assertFalse("用户界面不展示 HTTP 代号", text.contains("401"))
    }

    @Test
    fun `429 becomes rate limit advice`() {
        val text = FailureText.localize("HTTP 429 Too Many Requests: rate limit exceeded")
        assertFalse("用户界面不展示 HTTP 代号", text.contains("429"))
        assertTrue(text.contains("稍") || text.contains("等"))
        assertTrue(text.contains("渠道") || text.contains("模型"))
    }

    @Test
    fun `context overflow becomes switch-model advice`() {
        val text = FailureText.localize("HTTP 400: context_length_exceeded (maximum context length is 32768 tokens)")
        assertTrue(text.contains("上下文") || text.contains("窗口"))
        assertTrue(text.contains("模型"))
    }

    @Test
    fun `timeout becomes network advice`() {
        val text = FailureText.localize("java.net.SocketTimeoutException: timeout")
        assertTrue(text.contains("超时"))
        assertTrue(text.contains("timeout_ms") || text.contains("网络"))
    }

    @Test
    fun `unreachable network becomes connectivity advice`() {
        val text = FailureText.localize("Unable to resolve host \"api.example.com\": No address associated with hostname")
        assertTrue(text.contains("网络"))
    }

    @Test
    fun `5xx becomes retry or switch channel advice`() {
        val text = FailureText.localize("HTTP 502: Bad Gateway")
        assertFalse("用户界面不展示 HTTP 代号", text.contains("502") || text.contains("5xx"))
        assertTrue(text.contains("稍后") || text.contains("暂时"))
        assertTrue(text.contains("重试") || text.contains("渠道"))
    }

    @Test
    fun `generic english error keeps a redacted raw snippet`() {
        val text = FailureText.localize("Weird upstream failure with token Bearer abcdef123456789")
        assertTrue("应标注为执行出错", text.contains("执行出错"))
        assertTrue("应带可操作建议", text.contains("重试") || text.contains("反馈"))
        assertFalse("Bearer token 必须脱敏", text.contains("abcdef123456789"))
    }

    @Test
    fun `already chinese message is returned unchanged`() {
        val raw = "网络中断，已生成的内容保留在上面。点「继续生成」从断点接着写。"
        assertEquals(raw, FailureText.localize(raw))
    }

    @Test
    fun `blank maps to unknown error with next step`() {
        val text = FailureText.localize(null)
        assertTrue(text.contains("未知错误"))
        assertTrue(text.contains("重试"))
        assertTrue(text.contains("模型") || text.contains("渠道"))
        assertEquals(text, FailureText.localize("   "))
    }

    @Test
    fun `cancel is reported as stopped`() {
        assertEquals("任务已停止。", FailureText.localize("JobCancellationException: cancelled"))
    }

    // ---------------------------------------------------------------- 通知栏停止

    @Test
    fun `foreground service stays while tasks are still running`() {
        assertFalse(FgsStop.shouldStopService(setOf(1L)))
        assertFalse(FgsStop.shouldStopService(setOf(1L, 2L)))
    }

    @Test
    fun `foreground service may stop when no task is running`() {
        assertTrue(FgsStop.shouldStopService(emptySet()))
    }

    @Test
    fun `certificate validation failure is explained without raw java exception`() {
        val raw = "java.security.cert.CertPathValidatorException: Trust anchor for certification path not found."
        val text = FailureText.localize(raw)
        assertTrue("必须给用户可操作的说明: $text", text.contains("安全连接失败"))
        assertTrue("不能原样暴露 Java 异常", !text.contains("java.security.cert"))
        assertTrue("要说明常见原因(代理/时间/网络)", text.contains("代理") || text.contains("网络"))
    }
}
