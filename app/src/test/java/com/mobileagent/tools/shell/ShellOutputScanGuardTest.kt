package com.mobileagent.tools.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 成本修复（2026-11-08，真机 0.1.150）：run_shell 的输出封顶 + 目录扫描守卫。
 *
 * 真机证据：文件分析任务 165.3s / 输入 81.2k；期间一次 `du` 全量扫描吃满 120s 被 kill，
 * 大命令输出各约 20k 字符（≈5k tokens）且之后每步都随历史重发。
 *
 * 这里锁三件事（纯函数，不依赖 Android Context）：
 * ① 输出封顶 8k、首 2/3 + 尾 1/3（退出码/报错在尾部，不能只留开头）；
 * ② du/find 扫共享存储（或带 -exec）时把 timeout 夹到 20s；
 * ③ 超时结果必须给出"改用 list_dir / -maxdepth 1"的改法，否则模型会原路重试。
 */
class ShellOutputScanGuardTest {

    // ---------------------------------------------------------------- 输出封顶

    @Test
    fun `short output is untouched`() {
        val out = "exit=0\nhello"
        assertEquals(out, ShellTools.capShellOutput(out))
    }

    @Test
    fun `long output keeps head and tail and says how to read more`() {
        val head = "exit=0\n" + "H".repeat(3_000)
        val tail = "LAST-ERROR-LINE: permission denied"
        val out = head + "x".repeat(20_000) + tail
        val capped = ShellTools.capShellOutput(out)
        assertTrue("必须保留开头（退出码）", capped.startsWith("exit=0"))
        assertTrue("必须保留结尾（报错/最后结果）", capped.contains(tail))
        assertTrue("截断要有明确说明", capped.contains("已截断"))
        assertTrue("要告诉模型怎么拿全文", capped.contains("read_file"))
        assertTrue(
            "正文不超过 8k 预算（另加一段固定说明）",
            capped.length <= ShellTools.MAX_OUTPUT_CHARS + 300,
        )
    }

    @Test
    fun `cap uses explicit max and tolerates non-positive value`() {
        val out = "x".repeat(2_000) + "END"
        assertTrue(ShellTools.capShellOutput(out, maxChars = 300).length <= 300 + 300)
        assertEquals(
            "maxChars<=0 表示不截断（避免把结果误清空）",
            out,
            ShellTools.capShellOutput(out, maxChars = 0),
        )
    }

    @Test
    fun `default cap is eight thousand chars`() {
        assertEquals(8_000, ShellTools.MAX_OUTPUT_CHARS)
    }

    // ---------------------------------------------------------------- 目录扫描守卫

    @Test
    fun `shared-storage du and find are guarded`() {
        listOf(
            "du -sh /sdcard/Download",
            "du -ah /storage/emulated/0/KAI",
            "find /sdcard/Download -name '*.pdf'",
            "cd /sdcard && find . -type f",
            "ls /sdcard | du -sh *",
            "busybox find /sdcard -type f",
            "sudo du -sh /sdcard",
        ).forEach { assertTrue("应命中扫描守卫：$it", ShellTools.needScanGuard(it)) }
    }

    @Test
    fun `find with exec is guarded even outside shared storage`() {
        assertTrue(ShellTools.needScanGuard("find . -name '*.kt' -exec grep -l TODO {}"))
        assertTrue(ShellTools.needScanGuard("find /data/local/tmp -exec rm {} \\;"))
    }

    @Test
    fun `normal commands are not guarded`() {
        listOf(
            "ls -la /sdcard",
            "cat /sdcard/a.txt",
            "grep -rn du /sdcard/project", // "du" 只是搜索词，不是命令位置
            "echo find /sdcard", // 同上
            "du -sh /data/local/tmp", // 非共享存储、非 -exec
            "find . -name '*.kt'", // 工作区内轻量查找不夹超时
            "",
        ).forEach { assertFalse("不该命中扫描守卫：$it", ShellTools.needScanGuard(it)) }
    }

    @Test
    fun `scan timeout is clamped to twenty seconds and never widened`() {
        assertEquals(
            20_000L,
            ShellTools.clampScanTimeout(300_000L, "du -sh /sdcard/Download"),
        )
        assertEquals(
            "模型自己给的更小 timeout 仍优先",
            5_000L,
            ShellTools.clampScanTimeout(5_000L, "find /sdcard -name a"),
        )
        assertEquals(
            "非扫描命令保持原 timeout",
            300_000L,
            ShellTools.clampScanTimeout(300_000L, "ls -la /sdcard"),
        )
    }

    // ---------------------------------------------------------------- 接线守卫（真实入口路径）

    @Test
    fun `run shell tool wires both guards`() {
        val src = source("tools/shell/ShellTools.kt")
        assertTrue("工具层必须调用 capShellOutput", src.contains("ShellTools.capShellOutput("))
        assertTrue("必须把扫描守卫接到本次 timeout", src.contains("ShellTools.clampScanTimeout("))
        assertTrue("超时分支必须给出改法提示", src.contains("ShellTools.SCAN_TIMEOUT_HINT"))
        assertFalse(
            "不能再只保留开头（旧实现 output.take(MAX_OUTPUT_CHARS)）",
            src.contains("output.take(MAX_OUTPUT_CHARS)"),
        )
        assertTrue("上限必须是 8k", src.contains("MAX_OUTPUT_CHARS = 8_000"))
    }

    private fun source(rel: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/$rel"),
            File("app/src/main/java/com/mobileagent/$rel"),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到 $rel（工作目录=${File(".").absolutePath}）", found != null)
        return found!!.readText()
    }
}
