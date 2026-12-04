package com.mobileagent.tools.apk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 复审 P1-1：apk_repack_lab 以前把宿主 `/storage/emulated/0/...` 路径直接塞进 PRoot guest
 * （guest 里看不到 /storage），第一步 cd/apktool 就失败。现在工具层负责翻译成 /sdcard/...，
 * 这里锁"命令构造只接受 guest 路径且引用安全"的契约。
 */
class RepackGuestPathTest {

    private fun joined(commands: List<String>): String = commands.joinToString("\n")

    @Test
    fun `baseline commands use guest workdir and apk paths`() {
        val workdir = "/sdcard/KAI/cases/3/lab"
        val apk = "/sdcard/Download/in.apk"
        val commands = RepackLab.baselineCommands(workdir, apk)
        assertEquals("cd " + RepackLab.quote(workdir), commands.first())
        assertTrue(commands.any { it.contains("apktool d -f -o out " + RepackLab.quote(apk)) })
        assertFalse("命令里不能出现宿主 /storage 路径", joined(commands).contains("/storage/emulated"))
    }

    @Test
    fun `unpack commands use guest workdir`() {
        val commands = RepackLab.unpackCommands("/sdcard/KAI/cases/4/lab", "com.example.app")
        assertEquals("cd '/sdcard/KAI/cases/4/lab'", commands.first())
        assertTrue(commands.any { it.contains("frida-dexdump") && it.contains("com.example.app") })
        assertFalse(joined(commands).contains("/storage/emulated"))
    }

    @Test
    fun `quote escapes single quotes in case names`() {
        val commands = RepackLab.baselineCommands("/sdcard/KAI/cases/a'b/lab", "/sdcard/in.apk")
        assertTrue(commands.first().contains("a'\\''b"))
        assertEquals("'x'\\''y'", RepackLab.quote("x'y"))
    }
}
