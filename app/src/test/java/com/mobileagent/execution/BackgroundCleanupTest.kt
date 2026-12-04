package com.mobileagent.execution

import org.junit.Assert.*
import org.junit.Test

class BackgroundCleanupTest {

    @Test fun `tag is unique and prefixed`() {
        val a = BackgroundCleanup.newTag()
        val b = BackgroundCleanup.newTag()
        assertTrue(a.startsWith("kr"))
        assertEquals(14, a.length)
        assertNotEquals(a, b)
    }

    /**
     * 兜底清理只认 KAI 私有目录。
     *
     * 2026-10-19 用户反馈：旧实现把 /sdcard/KAI、/data/local/tmp/kai_ 也算进去，
     * 用户自己保留的 python 服务/工具（常放共享目录）会在 App 启动时被误杀。
     */
    @Test fun `only app private paths count as leftovers`() {
        assertTrue(
            BackgroundCleanup.isKaiLeftover(
                "/data/user/0/com.KAI.ai/files/linux/rootfs/usr/bin/python3 runner.py",
                "/",
            ),
        )
        assertTrue(BackgroundCleanup.isKaiLeftover("python3 helper.py", "/data/data/com.KAI.ai/files"))
        assertTrue(BackgroundCleanup.isKaiLeftover("tool", "/data/user_de/0/com.KAI.ai/files/bin"))

        // 共享目录：用户自己的脚本/服务，绝不能自动杀
        assertFalse(BackgroundCleanup.isKaiLeftover("python3 my_server.py", "/storage/emulated/0/KAI/sessions/46"))
        assertFalse(BackgroundCleanup.isKaiLeftover("frida-server", "/data/local/tmp/kai_tools"))
        assertFalse(BackgroundCleanup.isKaiLeftover("com.tencent.mm", "/data/data/com.tencent.mm"))
        assertFalse(BackgroundCleanup.isKaiLeftover("sleep 300", "/data/local/tmp"))

        // 带 tag 的进程走精确清理，不归兜底判断
        assertFalse(
            BackgroundCleanup.isKaiLeftover(
                "python3 x.py",
                "/data/user/0/com.KAI.ai/files KAI_RUN_TAG=kr1",
            ),
        )
    }

    @Test fun `cleanup script excludes itself and supports both modes`() {
        val tagged = BackgroundCleanup.buildScript("krABC123")
        assertTrue(tagged.contains("KAI_RUN_TAG=krABC123"))
        assertTrue(tagged.contains("continue"))

        val stale = BackgroundCleanup.buildScript(null)
        assertTrue(stale.contains("grep -aq"))
        assertTrue(stale.contains("/data/user/0/com.KAI.ai"))
        assertFalse("共享目录不再兜底清理", stale.contains("/sdcard/KAI/"))
        assertFalse(stale.contains("KAI_RUN_TAG=kr"))
        // 2026-10-19 事故：旧脚本每个进程起一个 tr，真机观测到 tr 卡在 98.6% CPU；不得再出现
        assertFalse("不得再用 tr 扫 /proc", stale.contains("tr '"))
        assertFalse(tagged.contains("tr '"))
    }
}
