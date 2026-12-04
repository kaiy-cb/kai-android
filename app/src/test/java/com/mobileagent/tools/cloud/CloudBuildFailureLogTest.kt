package com.mobileagent.tools.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-11-10 五图问题：云构建失败时客户端只显示最后 1200 字（daemon 堆栈尾部），
 * 用户和模型都看不到根因。这里锁住「按 anchor 提取根因段」的行为。
 */
class CloudBuildFailureLogTest {

    @Test
    fun `picks what went wrong instead of daemon tail`() {
        val log = "> Task :app:compileDebugKotlin FAILED\n\n* What went wrong:\n" +
            "Could not resolve org.jetbrains.kotlin:kotlin-stdlib:2.1.20\n\n* Try:\n" +
            "daemon shutdown noise\n".repeat(300)
        val out = extractBuildFailureLog(log, 1_200)
        assertTrue(out, out.contains("What went wrong"))
        assertTrue(out, out.contains("Could not resolve"))
        assertTrue(out.length <= 1_200)
        assertTrue("不能只剩 daemon 尾部", !out.trimStart().startsWith("daemon shutdown noise"))
    }

    @Test
    fun `falls back to tail when no anchor`() {
        val log = "x".repeat(5_000) + "LAST-LINE"
        val out = extractBuildFailureLog(log, 200)
        assertTrue(out, out.endsWith("LAST-LINE"))
        assertEquals(200, out.length)
    }

    @Test
    fun `blank input returns blank`() {
        assertEquals("", extractBuildFailureLog("  \n "))
    }

    @Test
    fun `anchor near start does not underflow`() {
        val log = "FAILURE: Build failed with an exception.\n" + "z".repeat(100)
        assertEquals(log.take(50).trim(), extractBuildFailureLog(log, 50))
    }

    @Test
    fun `plugin resolution anchor is found`() {
        val log = "> Task :app:settings failed\nPlugin [id: 'org.jetbrains.kotlin.android', version: '2.1.20'] was not found\n" +
            "BUILD FAILED in 14s\n".repeat(200)
        val out = extractBuildFailureLog(log, 800)
        assertTrue(out, out.contains("Plugin [id:"))
    }
}
