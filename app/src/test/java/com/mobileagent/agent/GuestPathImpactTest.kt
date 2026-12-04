package com.mobileagent.agent

import com.mobileagent.tools.shell.CommandRisk
import com.mobileagent.tools.shell.ShellTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 复审 P1-5 / P0-4④ / P2 的纯函数回归：
 * - `/proc/<pid>/root`、`/proc/self/root`、`/proc/<pid>/cwd` 根别名归一化（敏感路径判定不被绕过）；
 * - App 私有目录 → guest `/kai` 映射；
 * - [ShellTools.describeImpact] 自动生成 impact（不再把缺 impact 的调用打回模型）。
 */
class GuestPathImpactTest {

    @Test
    fun `proc root aliases are normalized to real paths`() {
        assertEquals(
            "/data/data/com.tencent.mm/files/x",
            ShellTools.normalizeRootPath("/proc/1/root/data/data/com.tencent.mm/files/x"),
        )
        assertEquals(
            "/data/data/com.x/token",
            ShellTools.normalizeRootPath("/proc/self/root/data/data/com.x/token"),
        )
        assertEquals("/foo", ShellTools.normalizeRootPath("/proc/1/cwd/foo"))
        // 嵌套别名也要剥
        assertEquals(
            "/data/data/com.y/a",
            ShellTools.normalizeRootPath("/proc/1/root/proc/self/root/data/data/com.y/a"),
        )
        // 普通 /proc 路径不受影响
        assertEquals("/proc/net/tcp", ShellTools.normalizeRootPath("/proc/net/tcp"))
        assertEquals("/proc/12345/status", ShellTools.normalizeRootPath("/proc/12345/status"))
    }

    @Test
    fun `proc root alias counts as sensitive root read`() {
        assertTrue(ShellTools.isSensitiveRootPath("/proc/1/root/data/data/com.tencent.mm/files"))
        assertTrue(ShellTools.isSensitiveRootPath("/proc/self/root/data/data/com.tencent.mm"))
        // 本 App 私有目录仍放行（含 /proc 别名形态）
        assertFalse(ShellTools.isSensitiveRootPath("/proc/1/root/data/data/com.KAI.ai/files/x"))
    }

    @Test
    fun `data local tmp is a shared scratch area not other app data`() {
        assertFalse(ShellTools.isSensitiveRootPath("/data/local/tmp"))
        assertFalse(ShellTools.isSensitiveRootPath("/data/local/tmp/kai_x/frida-server"))
        assertTrue(ShellTools.isSensitiveRootPath("/data/data/com.x/files"))
        assertTrue(ShellTools.isSensitiveRootPath("/data/system/users/0.xml"))
    }

    @Test
    fun `app private files map to kai inside the guest`() {
        assertEquals("/kai", ShellTools.toGuestPath("/data/user/0/com.KAI.ai/files"))
        assertEquals("/kai/a.txt", ShellTools.toGuestPath("/data/user/0/com.KAI.ai/files/a.txt"))
        assertEquals("/kai/a.txt", ShellTools.toGuestPath("/data/data/com.KAI.ai/files/a.txt"))
        // 已有 guest 路径原样保留
        assertEquals("/sdcard/KAI", ShellTools.guestPathForExec("/sdcard/KAI"))
        // 无法映射的返回 null（调用方必须报错，不能把宿主路径塞进 guest）
        assertNull(ShellTools.guestPathForExec("/data/data/com.tencent.mm/files/x"))
    }

    @Test
    fun `explicit app private paths inside commands are rewritten to kai`() {
        // 工具输出全文现在落在 files/session-outputs/；模型把它带进 env=linux 命令时要映射到 /kai
        assertEquals(
            "cat /kai/session-outputs/conv-1/s1-read_file-abc.txt",
            ShellTools.rewriteGuestPaths("cat /data/user/0/com.KAI.ai/files/session-outputs/conv-1/s1-read_file-abc.txt"),
        )
        assertEquals(
            "cp /kai/a.txt /sdcard/out.txt",
            ShellTools.rewriteGuestPaths("cp /data/data/com.KAI.ai/files/a.txt /storage/emulated/0/out.txt"),
        )
    }

    @Test
    fun `impact is generated from the command and its write targets`() {
        val assessment = CommandRisk.assess("cp payload /sdcard/KAI/out.txt", "/sdcard")
        val impact = ShellTools.describeImpact("cp payload /sdcard/KAI/out.txt", "/sdcard", assessment)
        assertNotNull(impact)
        assertTrue("要说明自动生成", impact.contains("自动生成"))
        assertTrue("要指出写入目标", impact.contains("/sdcard/KAI/out.txt"))
        assertTrue("要带风险原因", impact.contains("风险"))
        // 纯只读命令也能生成（只是不会有写入目标）
        val safeImpact = ShellTools.describeImpact(
            "ls -la /sdcard",
            "/sdcard",
            CommandRisk.assess("ls -la /sdcard", "/sdcard"),
        )
        assertTrue(safeImpact.isNotBlank())
    }
}
