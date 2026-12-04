package com.mobileagent.frida

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Frida 模板/命令生成（动态分析的专业起手式，命令拼错会白白浪费一轮）。 */
class FridaTemplatesTest {

    @Test
    fun `all templates are unique and non-empty`() {
        val ids = FridaTemplates.all.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.contains("ssl-pinning-bypass"))
        FridaTemplates.all.forEach { t ->
            assertTrue("template ${t.id} title is blank", t.title.isNotBlank())
            assertTrue("template ${t.id} description is blank", t.description.isNotBlank())
            assertTrue("template ${t.id} filename must end .js", t.fileName.endsWith(".js"))
            // 2026-10-27 安全加固：脚本正文迁到云端下发，APK 内只保留元数据；
            // 真机拉不到时 frida_template 会明确报错，而不是写空脚本。这里只校验
            // "万一本地带了正文" 的防御式包装。
            if (t.script.isNotBlank()) {
                assertTrue(
                    "template ${t.id} must be defensively wrapped",
                    t.script.contains("Java.perform") ||
                        t.script.contains("Interceptor") ||
                        t.script.contains("Module."),
                )
            }
        }
    }

    @Test
    fun `byId is case insensitive and catalog lists every template`() {
        assertEquals("java-hook", FridaTemplates.byId("JAVA-HOOK")?.id)
        val catalog = FridaTemplates.catalog()
        FridaTemplates.all.forEach { assertTrue(catalog.contains(it.id)) }
    }

    @Test
    fun `spawn command quotes values and supports pc or ondevice`() {
        val cmd = FridaCommands.spawn("com.example app", "/sdcard/KAI/cases/a/b.js")
        assertTrue(cmd.startsWith("frida -U -f 'com.example app' -l '/sdcard/KAI/cases/a/b.js'"))
        // 2026-11-16 真机取证：旧版 CLI（与 server 配套的 17.9.x）不认 --no-pause，
        // 默认不再附加；显式传 extraArgs 才带上。
        assertTrue("默认不该带 --no-pause（旧版 CLI 拒绝执行）：$cmd", !cmd.contains("--no-pause"))
        assertTrue(
            FridaCommands.spawn("com.x", "/x.js", extraArgs = "--no-pause").endsWith("--no-pause"),
        )
        val onDevice = FridaCommands.spawn("com.x", "/tmp/x.js", device = "-H 127.0.0.1:27042")
        assertTrue(onDevice.startsWith("frida -H 127.0.0.1:27042 -f 'com.x'"))
    }

    @Test
    fun `attach and ps commands are well formed`() {
        assertEquals("frida -U 'com.x' -l '/tmp/a.js'", FridaCommands.attach("com.x", "/tmp/a.js"))
        assertEquals("frida-ps -U | grep -i 'game'", FridaCommands.ps("game"))
        assertEquals("frida-ps -U", FridaCommands.ps(null))
    }

    @Test
    fun `env check probes abi frida server and processes`() {
        val cmd = FridaCommands.envCheck()
        assertTrue(cmd.contains("ro.product.cpu.abi"))
        assertTrue(cmd.contains("frida --version"))
        assertTrue(cmd.contains("/data/local/tmp/frida-server"))
        assertTrue(cmd.contains("ps -A"))
    }
}
