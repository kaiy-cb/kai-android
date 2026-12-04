package com.mobileagent.execution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 审计 P1-6 / P0-2 的执行器侧纯逻辑：
 * - 内置 Linux 命令**超时/被停止**时，当场按本轮 KAI_RUN_TAG 触发进程清理（不等任务结束）；
 * - execLinux 启动前做 guest 挂载自检（/sdcard 不可见 → 明确诊断而不是盲猜）。
 */
class LinuxExecCleanupTest {

    private val tag = "kr0123456789ab"

    @Test
    fun `timeout triggers immediate tag cleanup`() {
        var cleaned: String? = null
        val timedOut = ShellExecutor.ShellResult(exitCode = -1, stdout = "", stderr = "", timedOut = true)
        assertTrue(shouldCleanupGuestNow(timedOut))
        assertTrue(triggerGuestCleanup(tag, timedOut) { cleaned = it })
        assertEquals("必须用本轮的 tag 精确清理", tag, cleaned)
    }

    @Test
    fun `cancelled run triggers immediate tag cleanup`() {
        var cleaned: String? = null
        val cancelled = ShellExecutor.ShellResult(exitCode = -2, stdout = "", stderr = "[已被用户停止]")
        assertTrue(shouldCleanupGuestNow(cancelled))
        assertTrue(triggerGuestCleanup(tag, cancelled) { cleaned = it })
        assertEquals(tag, cleaned)
    }

    @Test
    fun `successful or untagged runs do not cleanup`() {
        var cleaned: String? = null
        val ok = ShellExecutor.ShellResult(exitCode = 0, stdout = "done", stderr = "")
        assertFalse(shouldCleanupGuestNow(ok))
        assertFalse(triggerGuestCleanup(tag, ok) { cleaned = it })
        assertNull(cleaned)

        val timedOut = ShellExecutor.ShellResult(-1, "", "", timedOut = true)
        assertFalse("没有 tag 时不能瞎清理", triggerGuestCleanup(null, timedOut) { cleaned = it })
        assertFalse(triggerGuestCleanup("   ", timedOut) { cleaned = it })
        assertNull(cleaned)
    }

    @Test
    fun `guest mount check runs before the user command`() {
        val wrapped = LinuxEnv.withMountCheck("echo hi")
        assertTrue("挂载自检要在命令最前面", wrapped.startsWith("if [ ! -d /sdcard ]; then "))
        assertTrue(wrapped.contains("exit 86"))
        assertTrue("用户命令在最后", wrapped.trimEnd().endsWith("echo hi"))
        assertTrue("自检必须在用户命令之前", wrapped.indexOf("exit 86") < wrapped.indexOf("echo hi"))
        // 只影响 execLinux 的 guest 命令；宿主 exec 不走这个包装
        assertTrue(wrapped.contains("内置 Linux 挂载异常"))
    }

    @Test
    fun `run tag is still injected for guest background cleanup`() {
        // 与 P1-6 配合：tag 注入格式不变（BackgroundCleanup 按它扫 environ）
        val tagged = ShellExecutor.withRunTag(LinuxEnv.withMountCheck("ls"), tag)
        assertTrue(tagged.startsWith("export KAI_RUN_TAG=$tag; "))
        assertTrue(tagged.contains("if [ ! -d /sdcard ]"))
        assertEquals("ls", ShellExecutor.withRunTag("ls", null))
    }

    // ---------- 复审 P1-2：单条命令的叶子 tag（超时只清自己，不误杀本轮后台服务） ----------

    @Test
    fun `leaf tag is unique per command and keeps the run tag prefix`() {
        val leaf = ShellExecutor.childRunTag(tag, 7)
        assertEquals("$tag-7", leaf)
        // 任务级收尾用 base tag：BackgroundCleanup 的 grep 是子串匹配，必须能命中叶子 tag
        val filter = BackgroundCleanup.buildScript(tag)
        assertTrue(
            "base tag 过滤串必须是叶子 tag 的子串（整轮收尾仍能全清）",
            leaf!!.contains(tag) && filter.contains("KAI_RUN_TAG=$tag"),
        )
        // 单条命令清理只用自己的叶子 tag，不会等于 base tag
        assertFalse(leaf == tag)
    }

    @Test
    fun `no run tag means no leaf tag`() {
        assertEquals(null, ShellExecutor.childRunTag(null, 3))
        assertEquals(null, ShellExecutor.childRunTag("   ", 3))
        assertEquals("kr1-1", ShellExecutor.childRunTag("kr1", 1))
    }
}
