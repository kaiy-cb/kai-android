package com.mobileagent.toolchain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 手机内置 Linux 的"电脑工具链"配置（安装命令顺序错了会白等十分钟）。 */
class ToolchainProfilesTest {

    @Test
    fun `profiles have unique ids and expected tools`() {
        val ids = ToolchainProfiles.all.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        val reverse = ToolchainProfiles.byId("REVERSE")!!
        // 真机取证 2026-11-16：Ubuntu 24.04 源里没有 jadx 包，写了永远装不上且拖累同批安装；
        // jadx 走云端 apk_analysis 或模型自行下载 release。
        assertTrue("jadx 不该出现在 apt 列表（Ubuntu 24.04 无此包）", !reverse.aptPackages.contains("jadx"))
        assertTrue(reverse.aptPackages.contains("radare2"))
        assertTrue(reverse.aptPackages.contains("apktool"))
        assertTrue(reverse.aptPackages.contains("openjdk-17-jre-headless"))
        assertTrue(reverse.pipPackages.contains("frida-tools"))
        assertTrue("脱壳链路要一起装上 frida-dexdump", reverse.pipPackages.contains("frida-dexdump"))
        val web = ToolchainProfiles.byId("web")!!
        assertTrue(web.aptPackages.contains("nodejs"))
    }

    @Test
    fun `install commands update apt before install and pip last`() {
        val cmds = ToolchainProfiles.installCommands(ToolchainProfiles.reverse)
        assertTrue(cmds.first().contains("DEBIAN_FRONTEND=noninteractive"))
        val update = cmds.indexOfFirst { it.startsWith("apt-get update") }
        val install = cmds.indexOfFirst { it.startsWith("apt-get install") }
        val pip = cmds.indexOfFirst { it.startsWith("pip3 install") }
        assertTrue(update in 0 until install)
        assertTrue(install < pip)
        assertTrue(cmds[install].contains("radare2"))
    }

    @Test
    fun `pip installs carry break-system-packages for pep 668`() {
        // 真机取证 2026-11-16：rootfs 是 Ubuntu 24.04（PEP 668），不带这个参数 pip 直接拒装，
        // 导致 reverse profile 装完后 frida-tools 一直缺失。
        val cmds = ToolchainProfiles.installCommands(ToolchainProfiles.reverse)
        val pip = cmds.first { it.startsWith("pip3 install") }
        assertTrue("pip 命令必须带 --break-system-packages：$pip", pip.contains("--break-system-packages"))
    }

    @Test
    fun `check command probes the tools users ask for`() {
        val cmd = ToolchainProfiles.checkCommand()
        listOf("uname -m", "java", "python3", "jadx", "apktool", "frida", "rizin", "node").forEach {
            assertTrue("missing probe: $it", cmd.contains(it))
        }
    }

    @Test
    fun `unknown profile is null`() {
        assertEquals(null, ToolchainProfiles.byId("nope"))
    }
}
