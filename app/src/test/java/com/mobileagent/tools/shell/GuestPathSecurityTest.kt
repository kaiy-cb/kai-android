package com.mobileagent.tools.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R2-P1 回归（audit-core 的 Guest/root 别名归一）：
 * - `/proc/(self|1|N)/root/...` 是 `/` 的等价别名（root 下可读），`normalizeRootPath` 必须先归一；
 * - `/proc/<pid>/cwd/...` 同理归一成相对 `/` 的路径；`/proc/net/tcp` 这类非 root 别名保持原样；
 * - 归一后的路径必须还能被 `isSensitiveRootPath` 判成敏感（否则 SEC-01 的读取审批会被别名绕过）；
 * - 宿主 App 私有目录在 PRoot guest 里映射成 `/kai`（审计 P0-2 的 guest 路径映射）。
 *
 * 说明：这些断言依赖 ShellTools 侧实现（另一负责人写域），本文件只锁行为口径。
 */
class GuestPathSecurityTest {

    @Test
    fun `proc root aliases normalize to the real filesystem view`() {
        assertEquals(
            "/data/data/com.tencent.mm/files",
            ShellTools.normalizeRootPath("/proc/1/root/data/data/com.tencent.mm/files"),
        )
        assertEquals(
            "/data/data/x",
            ShellTools.normalizeRootPath("/proc/self/root/data/data/x"),
        )
    }

    @Test
    fun `proc cwd alias normalizes and plain proc paths stay untouched`() {
        assertEquals("/foo", ShellTools.normalizeRootPath("/proc/1/cwd/foo"))
        assertEquals(
            "不是 root/cwd 别名的 /proc 路径保持原样（如网络表）",
            "/proc/net/tcp",
            ShellTools.normalizeRootPath("/proc/net/tcp"),
        )
    }

    @Test
    fun `normalized proc root alias is still judged sensitive`() {
        assertTrue(ShellTools.isSensitiveRootPath("/proc/1/root/data/data/com.x"))
        assertFalse(ShellTools.isSensitiveRootPath("/proc/1/root/sdcard/Download/a.txt"))
    }

    @Test
    fun `app private dirs map to kai in the guest`() {
        assertEquals("/kai/a", ShellTools.toGuestPath("/data/user/0/com.KAI.ai/files/a"))
        assertEquals("/kai/a", ShellTools.toGuestPath("/data/data/com.KAI.ai/files/a"))
        // 其它 App 的私有目录不映射（guest 里也不该能直接看到）
        assertNull(ShellTools.toGuestPath("/data/data/com.tencent.mm/files/a"))
    }
}
