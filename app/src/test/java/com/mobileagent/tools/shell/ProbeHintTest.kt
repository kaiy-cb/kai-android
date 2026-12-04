package com.mobileagent.tools.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「工具探测惯性」指路表单测（2026-11-18）：
 * 深度体验实测 AI 在 Android shell 里反复 command -v <工具>/全盘 find <工具>，
 * 却想不起 frida_deploy / env=linux / 云端分析。指路补丁按命令形态命中并在结果
 * 尾部追加提示。这里验证：① 各场景探测形态命中且文案指向正确工具；② 正常使用
 * 不误伤。
 */
class ProbeHintTest {

    private fun hint(cmd: String): String? = ShellTools.probeHintFor(cmd)

    @Test
    fun `frida 探测命中且指路 frida_deploy 与 env linux`() {
        val h = hint("command -v frida")
        assertNotNull(h)
        assertTrue(h!!.contains("frida_deploy"))
        assertTrue(h.contains("env=linux"))
        assertNotNull(hint("which frida-server"))
        assertNotNull(hint("find / -name frida 2>/dev/null"))
        assertNotNull(hint("frida-server --version"))
    }

    @Test
    fun `抓包工具探测命中 capture_workbench`() {
        val h = hint("which tcpdump")
        assertNotNull(h)
        assertTrue(h!!.contains("capture_workbench"))
        assertNotNull(hint("command -v mitmproxy"))
        assertNotNull(hint("find /data -name 'mitmproxy*' 2>/dev/null"))
    }

    @Test
    fun `jadx apktool 探测命中云端 apk_analysis`() {
        val h = hint("command -v jadx")
        assertNotNull(h)
        assertTrue(h!!.contains("apk_analysis"))
        assertNotNull(hint("apktool --version"))
    }

    @Test
    fun `ghidra ida 探测命中云端 binary_analysis`() {
        val h = hint("which ghidra")
        assertNotNull(h)
        assertTrue(h!!.contains("binary_analysis"))
        assertNotNull(hint("command -v ida64"))
    }

    @Test
    fun `python 探测命中 env linux`() {
        val h = hint("command -v python3")
        assertNotNull(h)
        assertTrue(h!!.contains("env=linux"))
        assertNotNull(hint("python3 --version"))
    }

    @Test
    fun `编译器探测命中 native 与 android_build`() {
        val h = hint("which gcc")
        assertNotNull(h)
        assertTrue(h!!.contains("native"))
        assertTrue(h.contains("android_build"))
        assertNotNull(hint("command -v ndk-build"))
        assertNotNull(hint("clang --version"))
    }

    @Test
    fun `node npm 探测命中 env linux`() {
        val h = hint("command -v node")
        assertNotNull(h)
        assertTrue(h!!.contains("env=linux"))
        assertNotNull(hint("npm -v"))
    }

    @Test
    fun `正常使用不误伤`() {
        // 真实业务命令（不是探测形态）不应指路
        assertNull(hint("ls /sdcard/Download"))
        assertNull(hint("cat /proc/net/tcp"))
        assertNull(hint("pm list packages | grep -i game"))
        assertNull(hint("su -c 'od -An -tx1 /dev/block/by-name/boot'"))
        // python 真在用（跑脚本）不是探测
        assertNull(hint("python3 analyze.py --input dump.txt"))
    }

    @Test
    fun `tcpdump 实际使用命中工作台指路`() {
        // 命令位置的 tcpdump（成功使用也要指路——插件遵循实测：AI 拿到 tcpdump 就自己造轮子）
        val h = ShellTools.tcpdumpUseHint("tcpdump -i any -s 0 -w /sdcard/capture/traffic.pcap -G 30")
        assertNotNull(h)
        assertTrue(h!!.contains("capture_workbench"))
        assertTrue(h.contains("env=linux"))
        assertNotNull(ShellTools.tcpdumpUseHint("echo ok; tcpdump -i wlan0 port 443"))
        assertNotNull(ShellTools.tcpdumpUseHint("su -c 'tcpdump -i any'"))
        // 参数里出现 tcpdump 不是命令位置：不误伤
        assertNull(ShellTools.tcpdumpUseHint("echo tcpdump is ready"))
        assertNull(ShellTools.tcpdumpUseHint("cat /sdcard/notes/tcpdump.txt"))
    }
}
