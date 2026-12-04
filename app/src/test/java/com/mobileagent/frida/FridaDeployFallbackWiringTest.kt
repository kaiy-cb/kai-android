package com.mobileagent.frida

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 接线守卫：frida_deploy 在「下载源全失败」时必须能复用本机已有二进制启动，
 * 而不是把用户卡在重新下载（2026-11-16 真机实测三源全失败、本机已有 17.9.11）。
 */
class FridaDeployFallbackWiringTest {

    private val src: String = File(
        "src/main/java/com/mobileagent/frida/FridaDeployTool.kt",
    ).readText()

    @Test
    fun `download failure reuses existing binary`() {
        val idx = src.indexOf("if (sha.isBlank())")
        assertTrue("应有下载失败分支", idx >= 0)
        val branch = src.substring(idx, minOf(src.length, idx + 1_400))
        assertTrue("失败分支应检查本机二进制", branch.contains("ls -l \$remoteBin"))
        assertTrue("失败分支应调用 startExisting", branch.contains("startExisting(remoteBin, port)"))
        assertTrue("复用成功要给出可读说明", branch.contains("fallback_reuse"))
        assertTrue("复用成功要返回 ok", branch.contains("ToolResult.ok("))
    }

    @Test
    fun `startExisting verifies process or port`() {
        val i = src.indexOf("private suspend fun startExisting")
        assertTrue("应有 startExisting 辅助函数", i >= 0)
        val body = src.substring(i, minOf(src.length, i + 900))
        assertTrue(body.contains("chmod 755"))
        assertTrue(body.contains("PortProbe.isListening(tcp, 27042)"))
        assertTrue(body.contains("proc.isNotBlank()"))
    }
}
