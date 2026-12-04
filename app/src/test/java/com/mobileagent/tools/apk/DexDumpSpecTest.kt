package com.mobileagent.tools.apk

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 自动脱壳（dex_dump，2026-11-16 逆向 P0③）：命令构造 + 接线守卫。 */
class DexDumpSpecTest {

    @Test
    fun `dump command targets remote server by pid with quoted output`() {
        val cmd = DexDumpSpec.dumpCmd(4242, "/sdcard/KAI/cases/c1/dexdump-1", "127.0.0.1", 27042)
        assertTrue("应连本机 frida-server", cmd.contains("-H 127.0.0.1:27042"))
        assertTrue("应按 pid attach", cmd.contains("-p 4242"))
        assertTrue("输出目录要引号防空格", cmd.contains("-o '/sdcard/KAI/cases/c1/dexdump-1'"))
    }

    @Test
    fun `install command carries pep668 flag`() {
        // Ubuntu 24.04（PEP 668）：不带 --break-system-packages 会直接拒装（真机取证 2026-11-16）
        assertTrue(DexDumpSpec.installCmd().contains("--break-system-packages"))
    }

    @Test
    fun `install pins frida python package to server version when known`() {
        // 真机取证（2026-11-16）：CLI 与 server 版本不配套报 `Unable to start idund`
        assertTrue(DexDumpSpec.installCmd("17.9.11").contains("\"frida==17.9.11\""))
        assertTrue("无版本时不硬造 pin", DexDumpSpec.installCmd(null).doesNotContainMarker())
    }

    private fun String.doesNotContainMarker(): Boolean = !contains("frida==")

    @Test
    fun `launch command uses monkey launcher category`() {
        assertEquals(
            "monkey -p com.demo.app -c android.intent.category.LAUNCHER 1",
            DexDumpSpec.launchCmd("com.demo.app"),
        )
    }

    @Test
    fun `dex dump tool is registered catalogued and wired to fix and server`() {
        val registry = File("src/main/java/com/mobileagent/tools/ToolRegistry.kt").readText()
        assertTrue("ToolRegistry 应注入", registry.contains("dexDumpTool: com.mobileagent.tools.apk.DexDumpTool"))
        assertTrue("ToolRegistry 应注册", registry.contains("put(dexDumpTool.name, dexDumpTool)"))
        val catalog = File("src/main/java/com/mobileagent/tools/ToolCatalog.kt").readText()
        assertTrue("应归入 reverse 组（否则 fail-open 撑大每轮 schema）", catalog.contains("\"dex_dump\""))
        val tool = File("src/main/java/com/mobileagent/tools/apk/DexDumpTool.kt").readText()
        assertTrue("dump 前应确保 frida-server 在跑", tool.contains("FridaCommands.ensureServer("))
        assertTrue("输出目录要翻译成 guest 路径", tool.contains("guestPathForExec"))
        assertTrue("dump 后应联动 dex 头修复", tool.contains("DexFixer.fixDirectory"))
        assertTrue("自动安装必须带 PEP668 参数", tool.contains("--break-system-packages"))
    }
}
