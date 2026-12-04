package com.mobileagent.tools.shell

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 逆向档审批放宽（2026-11-18 用户拍板：让逆向用户少点几次"允许"）。
 * 实测依据：像素危城逆向任务 24 分钟被问 5 次——工具探测×2、su×1、变量写×2，全是侦察日常。
 * 边界：**只放"读"**——写动词/重定向/命令替换/SEVERE 词出现 → 一律不放宽照问。
 */
class ReverseRelaxTest {

    // ---------- 应当放宽（逆向侦察日常） ----------

    @Test
    fun `tool probe loops relaxed`() {
        assertTrue(ReverseRelax.canRelax("for c in python3 python python3.11 node lua; do command -v \$c >/dev/null 2>&1 && echo \$c; done"))
        assertTrue(ReverseRelax.canRelax("for t in jadx apktool aapt2; do which \$t; done"))
        assertTrue(ReverseRelax.canRelax("which java jadx apktool aapt2 python3 unzip 2>/dev/null"))
    }

    @Test
    fun `su wrapped readonly recon relaxed`() {
        assertTrue(ReverseRelax.canRelax("su -c 'cat /data/app/~~x/com.leiting/base.apk > /dev/null' "))
        assertTrue(ReverseRelax.canRelax("su -c 'ls /data/app' "))
        assertTrue(ReverseRelax.canRelax("su -c 'dumpsys package com.leiting.xswc' "))
        assertTrue(ReverseRelax.canRelax("su -c 'cat /proc/self/maps | head -5' "))
        // 多段只读链
        assertTrue(ReverseRelax.canRelax("su -c 'ls /data/app; echo ---; stat /data/app' "))
    }

    // ---------- 不放宽（写/危险/不可见载荷照问） ----------

    @Test
    fun `mutating words block relaxation`() {
        assertFalse(ReverseRelax.canRelax("su -c 'pm disable com.x'"))
        assertFalse(ReverseRelax.canRelax("su -c 'rm -rf /data/x'"))
        assertFalse(ReverseRelax.canRelax("for c in a b; do command -v \$c && kill \$c; done"))
    }

    @Test
    fun `file writes block relaxation`() {
        assertFalse(ReverseRelax.canRelax("su -c 'cat /data/app/x.apk > /sdcard/x.apk'"))
        assertFalse(ReverseRelax.canRelax("for c in a b; do which \$c >> /sdcard/found.txt; done"))
    }

    @Test
    fun `substitution and severe block relaxation`() {
        assertFalse(ReverseRelax.canRelax("su -c 'echo \$(reboot)'"))
        assertFalse(ReverseRelax.canRelax("su -c 'setprop x.y z'"))
    }

    @Test
    fun `su executing non readonly inner command not relaxed`() {
        // su 载荷是解释器/写命令 → 不放宽
        assertFalse(ReverseRelax.canRelax("su -c 'python3 -c \"print(1)\"'"))
        assertFalse(ReverseRelax.canRelax("su -c 'cp /data/a /sdcard/b'"))
    }

    // ---------- 命令替换只读放行（E2E 密度测试抓到的模型真实形态） ----------

    @Test
    fun `readonly command substitution relaxed`() {
        // 模型最常用形态：取 APK 路径（$() 里全只读管道）再 su 探测
        assertTrue(ReverseRelax.canRelax(
            "APK=\$(su -c pm path com.leiting.xswc | head -1 | cut -d: -f2) su -c id"
        ))
        assertTrue(ReverseRelax.canRelax("echo \$(pm path com.x | head -1)"))
        assertTrue(ReverseRelax.canRelax("su -c 'echo \$(pm path com.x | cut -d: -f2)'"))
        // 反引号同规则
        assertTrue(ReverseRelax.canRelax("echo `pm path com.x | head -1`"))
    }

    @Test
    fun `substitution with mutating body not relaxed`() {
        assertFalse(ReverseRelax.canRelax("echo \$(pm disable com.x)"))
        assertFalse(ReverseRelax.canRelax("echo \$(su -c 'rm -rf /data/x')"))
        assertFalse(ReverseRelax.canRelax("echo \$(reboot)"))
        // 替换体只读、但外层是写 → 仍拒
        assertFalse(ReverseRelax.canRelax("echo \$(pm path com.x) > /sdcard/pwn.txt"))
    }

    @Test
    fun `plain commands without su or probe not relaxed by this path`() {
        // ③ 之后纯只读正文也放（AUTO 档本就不问这些，行为无退化）；
        // 非白名单命令（am/curl 等）仍不放——照走审批链
        assertTrue(ReverseRelax.canRelax("cd /sdcard && ls"))
        assertTrue(ReverseRelax.canRelax("cat /sdcard/a.txt"))
        assertFalse(ReverseRelax.canRelax("am start -a android.intent.action.VIEW"))
        assertFalse(ReverseRelax.canRelax("curl http://example.com"))
    }
}
