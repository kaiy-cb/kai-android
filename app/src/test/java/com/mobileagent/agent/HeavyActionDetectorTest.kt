package com.mobileagent.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeavyActionDetectorTest {

    private fun shell(command: String): String =
        "{\"command\":" + quote(command) + "}"

    private fun quote(s: String): String =
        "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    @Test
    fun `detects package installs and downloads`() {
        assertNotNull(HeavyActionDetector.label("run_shell", shell("python3 -m pip install matplotlib")))
        assertNotNull(HeavyActionDetector.label("run_shell", shell("apt-get install -y cmake curl")))
        assertNotNull(HeavyActionDetector.label("run_shell", shell("apt-get update -qq")))
        assertNotNull(HeavyActionDetector.label("run_shell", shell("npm install")))
        assertNotNull(HeavyActionDetector.label("run_shell", shell("git clone https://github.com/x/y")))
        assertNotNull(HeavyActionDetector.label("run_shell", shell("curl -L -o /sdcard/x.zip https://a/b")))
        assertNotNull(HeavyActionDetector.label("download_file", "{}"))
    }

    @Test
    fun `detects real mount and remount calls`() {
        assertNotNull(HeavyActionDetector.label("run_shell", shell("mount -o rw,remount /system")))
        assertNotNull(HeavyActionDetector.label("run_shell", shell("su -c \"mount -o rw,remount /system\"")))
        assertNotNull(HeavyActionDetector.label("run_shell", shell("umount /data/local/tmp/x")))
        assertNotNull(HeavyActionDetector.label("run_shell", shell("echo x; mount /system")))
    }

    @Test
    fun `ignores read-only and connectivity commands`() {
        assertNull(HeavyActionDetector.label("run_shell", shell("ls -la /sdcard")))
        assertNull(HeavyActionDetector.label("run_shell", shell("cat /sdcard/a.txt")))
        assertNull(HeavyActionDetector.label("run_shell", shell("python3 -m pip --version")))
        assertNull(HeavyActionDetector.label("run_shell", shell("curl -sS -o /dev/null https://api.github.com")))
        assertNull(HeavyActionDetector.label("run_shell", shell("curl -sI https://pypi.org")))
        // 审计真机误拦：命令里只是出现 mount 字样/路径，不是挂载动作
        assertNull(HeavyActionDetector.label("run_shell", shell("echo 'mount -o remount,rw /system'")))
        assertNull(HeavyActionDetector.label("run_shell", shell("grep -rn mount /proc/mounts")))
        assertNull(HeavyActionDetector.label("run_shell", shell("ls -ld /proc/1/root/data/data/aidepro.top/no_backup/ndksupport-1710240003/android-ndk-aide/build")))
        assertNull(HeavyActionDetector.label("read_file", "{}"))
    }

    // ---------- 复审 P0-4①：PRoot 沙箱（env=linux）内的装包/克隆/下载不拦 ----------

    private fun linuxShell(command: String): String =
        "{\"command\":" + quote(command) + ",\"env\":\"linux\"}"

    @Test
    fun `linux guest installs are not heavy actions`() {
        // 内置 Ubuntu rootfs 里 apt/pip/npm/git clone/curl -o 都可完全回退（删 rootfs 即还原）
        assertNull(HeavyActionDetector.label("run_shell", linuxShell("apt-get install -y cmake")))
        assertNull(HeavyActionDetector.label("run_shell", linuxShell("pip3 install matplotlib")))
        assertNull(HeavyActionDetector.label("run_shell", linuxShell("npm install -g pnpm")))
        assertNull(HeavyActionDetector.label("run_shell", linuxShell("git clone https://github.com/x/y")))
        assertNull(HeavyActionDetector.label("run_shell", linuxShell("curl -L -o /sdcard/x.zip https://a/b")))
        // env 大小写/空白容忍
        assertNull(HeavyActionDetector.label("run_shell", "{\"command\":\"apt-get install -y vim\",\"env\":\" LINUX \"}"))
        assertTrue(HeavyActionDetector.isLinuxGuest("{\"command\":\"ls\",\"env\":\"linux\"}"))
        assertFalse(HeavyActionDetector.isLinuxGuest("{\"command\":\"ls\"}"))
    }

    @Test
    fun `host-side pm and mount stay heavy even with env linux`() {
        // pm install 是宿主真实变更（guest 里也没有 pm），不能因为 env=linux 就免闸；
        // 挂载同样保留判定（防御性：沙箱里也不该静默 mount/remount）。
        assertNotNull(HeavyActionDetector.label("run_shell", linuxShell("pm install -r /data/local/tmp/a.apk")))
        assertNotNull(HeavyActionDetector.label("run_shell", linuxShell("mount -o rw,remount /system")))
        // download_file 永远是宿主下载，不受 env 影响
        assertNotNull(HeavyActionDetector.label("download_file", "{}"))
    }
}
