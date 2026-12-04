package com.mobileagent.frida

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Frida 通道参数化（P0②）：连接参数生成 + 工具接线守卫。 */
class FridaDeviceArgTest {

    @Test
    fun `default targets local server on 27042`() {
        assertEquals("-H 127.0.0.1:27042", FridaCommands.deviceArg(null, null))
        assertEquals("-H 127.0.0.1:27042", FridaCommands.deviceArg("", null))
    }

    @Test
    fun `host and port are honoured`() {
        assertEquals("-H 192.168.1.9:27043", FridaCommands.deviceArg("192.168.1.9", 27043))
        assertEquals("-H 10.0.0.2:27042", FridaCommands.deviceArg(" 10.0.0.2 ", null))
        assertEquals("-H 127.0.0.1:65535", FridaCommands.deviceArg(null, 99999))
    }

    @Test
    fun `frida tools accept host port and usb switch`() {
        val tools = File("src/main/java/com/mobileagent/frida/FridaTools.kt").readText()
        assertTrue("frida_run 应走 deviceArg", tools.contains("FridaCommands.deviceArg(args.str(\"host\")"))
        assertTrue("应支持 usb(-U)", tools.contains("\"-U\""))
        assertTrue("schema 应有 host", tools.contains("\"host\" to prop(\"string\""))
        assertTrue("schema 应有 port", tools.contains("\"port\" to prop(\"integer\""))
        assertTrue("不应再写死 27042", !tools.contains("-H 127.0.0.1:27042"))
    }

    @Test
    fun `ensure server probes port and starts existing binary with setsid`() {
        val cmd = FridaCommands.ensureServer(27043)
        assertTrue("应按端口探测 /proc/net/tcp", cmd.contains("printf %04X 27043"))
        assertTrue("应用 setsid 启动脱离会话存活", cmd.contains("setsid"))
        assertTrue("应监听指定端口", cmd.contains("127.0.0.1:27043"))
        assertTrue("已有监听时不应重复启动", cmd.contains("echo LISTENING ||"))
    }

    @Test
    fun `frida run falls back to linux side cli with version pinned install`() {
        // 真机取证 2026-11-16：frida CLI 在内置 Linux（PRoot）里，Android 侧没有；
        // 安装命令抽到 FridaCommands.pipInstallCliCmd（PEP668 参数 + server 版本 pin）。
        val tools = File("src/main/java/com/mobileagent/frida/FridaTools.kt").readText()
        assertTrue("frida_run 应支持走内置 Linux", tools.contains("execLinux("))
        assertTrue("安装走统一命令构造（含 PEP668/版本 pin）", tools.contains("FridaCommands.pipInstallCliCmd"))
        assertTrue("连本机 server 前应确保其在跑", tools.contains("FridaCommands.ensureServer("))
        assertTrue("脚本路径要翻译成 guest 路径", tools.contains("guestPathForExec"))
    }

    @Test
    fun `capture workbench pip install also carries pep668 flag`() {
        val capture = File("src/main/java/com/mobileagent/tools/web/CaptureTools.kt").readText()
        assertTrue("抓包自动安装也要带 --break-system-packages", capture.contains("--break-system-packages"))
    }

    @Test
    fun `cli install pins frida to server version`() {
        // 真机取证（2026-11-16）：CLI 17.26 ↔ server 17.9 不配套报
        // `Unable to start idund: idund did not start listening`——pin 同版本 + 让
        // pip resolver 自动选兼容的 frida-tools（只 pin frida 会依赖打架）。
        assertEquals(
            "pip3 install --no-cache-dir -q --break-system-packages \"frida==17.9.11\" frida-tools",
            FridaCommands.pipInstallCliCmd("17.9.11"),
        )
        assertTrue("无版本时正常装最新", FridaCommands.pipInstallCliCmd(null).endsWith("frida-tools"))
        assertTrue(FridaCommands.pipInstallCliCmd(" ").endsWith("frida-tools"))
        assertTrue("要探测 server 版本", FridaCommands.serverVersionCmd().contains("--version"))
    }

    @Test
    fun `run tool wires version pin and known issue hints`() {
        val tools = File("src/main/java/com/mobileagent/frida/FridaTools.kt").readText()
        assertTrue("frida_run 安装前应探测 server 版本", tools.contains("FridaCommands.serverVersionCmd()"))
        assertTrue("安装命令应带版本 pin", tools.contains("FridaCommands.pipInstallCliCmd"))
        assertTrue("输出应附已知问题提示", tools.contains("knownIssueHints"))
    }

    @Test
    fun `known issue hints explain idund and missing java bridge`() {
        val hint1 = com.mobileagent.frida.FridaOutput.knownIssueHints("x Unable to start idund: idund did not start listening y")
        assertTrue(hint1.contains("版本不配套"))
        val hint2 = com.mobileagent.frida.FridaOutput.knownIssueHints("ReferenceError: Java is not defined")
        assertTrue(hint2.contains("Java bridge"))
        assertTrue(com.mobileagent.frida.FridaOutput.knownIssueHints("normal output").isEmpty())
    }

    @Test
    fun `java templates carry bridge guard in cloud asset`() {
        // 防回归：以后新增 Java 系模板必须带 guard（Frida 17+ 无内置 Java bridge）。
        // 模板是**服务端资产**（server/kai-backend/assets/frida_templates.json），
        // 开源仓库不包含服务端：找不到文件时跳过（assumeTrue），自建后端时会自动生效。
        val asset = listOf(
            File("../server/kai-backend/assets/frida_templates.json"),
            File("../../server/kai-backend/assets/frida_templates.json"),
            File("server/kai-backend/assets/frida_templates.json"),
        ).firstOrNull { it.isFile }
        org.junit.Assume.assumeTrue("服务端 frida 模板不在开源仓库，跳过", asset != null)
        val templates = kotlinx.serialization.json.Json.parseToJsonElement(asset!!.readText())
            .let { it as kotlinx.serialization.json.JsonObject }
            .let { it["templates"] as kotlinx.serialization.json.JsonArray }
        var javaCount = 0
        var guarded = 0
        for (t in templates) {
            val o = t as kotlinx.serialization.json.JsonObject
            val id = (o["id"] as kotlinx.serialization.json.JsonPrimitive).content
            val script = (o["script"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: ""
            if (script.contains("Java.perform")) {
                javaCount++
                if (script.contains("typeof Java")) guarded++
            } else if (id in setOf("native-hook", "il2cpp-runtime")) {
                assertTrue("native 模板不该被塞 Java guard：$id", !script.contains("typeof Java ==="))
            }
        }
        assertTrue("应有 Java 系模板", javaCount >= 8)
        assertEquals("所有 Java 系模板都要带 guard", javaCount, guarded)
    }
}
