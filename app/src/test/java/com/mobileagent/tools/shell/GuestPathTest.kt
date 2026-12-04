package com.mobileagent.tools.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 内置 Linux（PRoot guest）的路径翻译（审计 P0-2）。
 *
 * 真机事故：默认工作区是 `/storage/emulated/0/KAI/sessions/<id>`，而 guest 里 `/storage`
 * 不可达（`ls /storage` → Permission denied），于是每条 `env=linux` 命令都在第一步
 * `cd /storage/emulated/0/...: No such file or directory` 失败（#43/#46/#52/#54/#56/#68）。
 */
class GuestPathTest {

    @Test
    fun `storage paths are translated to sdcard`() {
        assertEquals("/sdcard", ShellTools.toGuestPath("/storage/emulated/0"))
        assertEquals("/sdcard/KAI/sessions/14", ShellTools.toGuestPath("/storage/emulated/0/KAI/sessions/14"))
        assertEquals("/sdcard", ShellTools.toGuestPath("/storage/self/primary"))
        assertEquals("/sdcard/Download/a.txt", ShellTools.toGuestPath("/storage/self/primary/Download/a.txt"))
        // 已经是 guest 路径：原样返回
        assertEquals("/sdcard/x", ShellTools.toGuestPath("/sdcard/x"))
        // 结尾斜杠归一化
        assertEquals("/sdcard/KAI", ShellTools.toGuestPath("/storage/emulated/0/KAI/"))
    }

    @Test
    fun `unmappable storage and other paths return null`() {
        // 外置 SD 卡 / 多用户卷 guest 里都不可见：不能瞎映射成 /sdcard
        assertNull(ShellTools.toGuestPath("/storage/1234-ABCD/x"))
        assertNull(ShellTools.toGuestPath("/storage/emulated/1/x"))
        assertNull(ShellTools.toGuestPath("/data/data/com.tencent.mm/x"))
        assertNull(ShellTools.toGuestPath("relative/path"))
        assertNull(ShellTools.toGuestPath("   "))
    }

    @Test
    fun `guest visible paths keep native dirs and skip unknown ones`() {
        assertEquals("/sdcard/KAI/sessions/7", ShellTools.guestVisiblePath("/storage/emulated/0/KAI/sessions/7"))
        assertEquals("/sdcard/Download", ShellTools.guestVisiblePath("/sdcard/Download"))
        assertEquals("/kai/bin", ShellTools.guestVisiblePath("/kai/bin"))
        assertEquals("/data/local/tmp/kai_x", ShellTools.guestVisiblePath("/data/local/tmp/kai_x"))
        assertEquals("/root/proj", ShellTools.guestVisiblePath("/root/proj"))
        assertEquals("/tmp/x", ShellTools.guestVisiblePath("/tmp/x"))
        // guest 里不存在也没映射规则：返回 null → 调用方不 cd
        assertNull(ShellTools.guestVisiblePath("/storage/1234-ABCD/x"))
        // App 私有目录现在映射到 guest /kai（复审 P2）
        assertEquals("/kai/bin", ShellTools.guestVisiblePath("/data/data/com.KAI.ai/files/bin"))
    }

    @Test
    fun `explicit cd paths inside the command are rewritten`() {
        assertEquals(
            "cd /sdcard/Download && ls -la",
            ShellTools.rewriteGuestPaths("cd /storage/emulated/0/Download && ls -la"),
        )
        assertEquals(
            "tar -czf /sdcard/out.tgz /kai/src",
            ShellTools.rewriteGuestPaths("tar -czf /storage/self/primary/out.tgz /kai/src"),
        )
        // 前缀后是数字（另一个卷/同名目录）不能误伤
        assertEquals(
            "ls /storage/emulated/01/x",
            ShellTools.rewriteGuestPaths("ls /storage/emulated/01/x"),
        )
    }

    @Test
    fun `linux command maps the default session workdir`() {
        // 契约：默认工作区（宿主 /storage/emulated/0/KAI/sessions/N）必须被翻译成 /sdcard/...，
        // 且最终命令里不能再出现 /storage/emulated（审计 P0-2 的单测要求）。
        val full = ShellTools.linuxCommand("/storage/emulated/0/KAI/sessions/7", "python3 -V")
        assertEquals("cd '/sdcard/KAI/sessions/7' && python3 -V", full)
        assertFalse("命令里不能残留 /storage/emulated 的 cd", full.contains("/storage/emulated"))
    }

    @Test
    fun `linux command skips cd when workdir cannot be mapped`() {
        // 映射不到就不 cd，让 guest 用默认目录（不能拼出一个不存在的路径让整条命令失败）
        assertEquals("ls", ShellTools.linuxCommand("/storage/1234-ABCD/x", "ls"))
        // App 私有目录映射到 /kai：cd 仍保留（guest 里 /kai 是真实存在的挂载点）
        assertEquals("cd '/kai/bin' && ls", ShellTools.linuxCommand("/data/data/com.KAI.ai/files/bin", "ls"))
        // 命令里的 cd 仍然会被改写
        assertEquals(
            "cd '/sdcard/KAI' && cd /sdcard/Download && ls",
            ShellTools.linuxCommand("/sdcard/KAI", "cd /storage/emulated/0/Download && ls"),
        )
    }

    @Test
    fun `android env workdir is untouched`() {
        // 非 linux 模式不能受 guest 映射影响：ShellTools 的 android 分支仍用原 workdir；
        // 这里锁住"映射只发生在 linux 分支"的纯函数边界（android 分支不做 toGuestPath）。
        assertNull(ShellTools.toGuestPath("/data/local/tmp/x"))
        assertEquals("/data/local/tmp/x", ShellTools.guestVisiblePath("/data/local/tmp/x"))
    }
}
