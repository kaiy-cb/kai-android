package com.mobileagent.execution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ShellExecutor 进程执行核心的回归测试。
 *
 * 背景：曾因取消判断传反（把"协程是否存活"当"是否应停止"），导致所有 shell 命令
 * 启动 100ms 后就被当作"已被用户停止"强杀——root 检测、终端工具全部失效。
 * 这组测试锁死取消语义：shouldStop 恒为 false 时命令必须完整跑完。
 */
class ShellExecutorTest {

    private val isWindows = System.getProperty("os.name").lowercase().contains("windows")

    private fun echoCmd(): List<String> =
        if (isWindows) listOf("cmd.exe", "/c", "echo", "hello") else listOf("sh", "-c", "echo hello")

    private fun sleepCmd(seconds: Int): List<String> =
        if (isWindows) {
            listOf("powershell", "-NoProfile", "-Command", "Start-Sleep -s $seconds")
        } else {
            listOf("sh", "-c", "sleep $seconds")
        }

    /**
     * 运行标记注入：宿主 shell 与内置 Linux 共用同一格式（任务结束按它精确清理）。
     * 没有标签时命令必须原样执行（debug/引导阶段不能凭空多出 export）。
     */
    @Test
    fun `run tag is injected only when present`() {
        assertEquals("echo hi", ShellExecutor.withRunTag("echo hi", null))
        assertEquals("echo hi", ShellExecutor.withRunTag("echo hi", "   "))
        assertEquals("export KAI_RUN_TAG=kr0123456789ab; echo hi", ShellExecutor.withRunTag("echo hi", "kr0123456789ab"))
    }

    @Test
    fun `command completes normally when not cancelled`() {
        val result = execProcess(echoCmd(), 10_000, shouldStop = { false })
        assertEquals(0, result.exitCode)
        assertTrue("stdout 应包含 hello，实际：${result.stdout}", result.stdout.contains("hello"))
        assertTrue(!result.timedOut)
    }

    @Test
    fun `missing executable returns failure instead of throwing`() {
        val result = execProcess(listOf("codex-no-such-command-for-root-probe"), 10_000, shouldStop = { false })

        assertEquals(-1, result.exitCode)
        assertFalse(result.stderr.isBlank())
        assertFalse(result.timedOut)
    }

    @Test
    fun `long command is NOT killed when shouldStop stays false`() {
        // 曾在这里被错误杀死（exit=-2）；正常运行必须拿到 exit=0
        val result = execProcess(sleepCmd(2), 15_000, shouldStop = { false })
        assertEquals("正常协程存活时命令不应被取消", 0, result.exitCode)
        assertTrue(!result.timedOut)
    }

    @Test
    fun `cancelled command returns quickly with exit -2`() {
        val started = System.currentTimeMillis()
        val result = execProcess(sleepCmd(30), 60_000, shouldStop = { true })
        val cost = System.currentTimeMillis() - started
        assertEquals(-2, result.exitCode)
        assertTrue("取消后应在 3 秒内返回，实际 ${cost}ms", cost < 3_000)
        assertTrue(result.stderr.contains("已被用户停止"))
    }

    @Test
    fun `timeout kills the process and marks timedOut`() {
        val result = execProcess(sleepCmd(30), 800, shouldStop = { false })
        assertTrue(result.timedOut)
        assertEquals(-1, result.exitCode)
    }
}
