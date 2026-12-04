package com.mobileagent.execution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 审计 P1-9：root 通道的环境净化。
 *
 * 真机事故：`run_shell as_root` 走带 Termux / LD_LIBRARY_PATH 注入的 buildPreparedCommand，
 * 系统二进制（app_process/screencap/uiautomator）被污染 → `CANNOT LINK libbinder_ndk` / segfault
 * （#61/#62/#37）；而 App 自己的 dump_screen 走 execSystem（先 unset）一切正常。
 * 修法：root 通道默认 `unset LD_LIBRARY_PATH LD_PRELOAD`（保留工具箱 PATH），
 * Termux 库路径只在命令**显式引用 Termux 绝对路径**时注入。
 */
class ShellRootEnvTest {

    private fun preparedByRoot(command: String): String = buildPreparedCommand(
        privateBinPath = "/data/data/com.x/files/bin",
        basePathValue = "/data/data/com.x/files/bin:\$PATH",
        command = command,
        clearLinker = true,
        injectTermuxLib = needsTermuxLibPath(command),
    )

    @Test
    fun `root channel clears linker environment before PATH`() {
        val prepared = preparedByRoot("uiautomator dump /sdcard/window.xml")
        assertTrue("root 通道必须先 unset LD_LIBRARY_PATH LD_PRELOAD", prepared.contains("unset LD_LIBRARY_PATH LD_PRELOAD;"))
        assertTrue(
            "unset 必须发生在设置 PATH 之前",
            prepared.indexOf("unset LD_LIBRARY_PATH LD_PRELOAD;") < prepared.indexOf("export PATH="),
        )
        // 系统命令不引用 Termux：不能再挂 Termux 的库路径
        assertFalse("系统命令不能被 Termux 库路径污染", prepared.contains("export LD_LIBRARY_PATH="))
        // 工具箱 PATH 仍保留（便利性不能因为净化丢掉）
        assertTrue(prepared.contains("export PATH=/data/data/com.x/files/bin:\$PATH;"))
    }

    @Test
    fun `termux lib path is injected only for explicit termux references`() {
        assertTrue(needsTermuxLibPath("/data/data/com.termux/files/usr/bin/aapt2 --version"))
        assertTrue(needsTermuxLibPath("/proc/1/root/data/data/com.termux/files/usr/bin/frida-server"))
        assertFalse(needsTermuxLibPath("uiautomator dump /sdcard/window.xml"))
        assertFalse(needsTermuxLibPath("screencap -p /sdcard/s.png"))
        assertFalse(needsTermuxLibPath("ls -la /sdcard/Download"))

        val termux = preparedByRoot("/data/data/com.termux/files/usr/bin/aapt2 --version")
        assertTrue("显式引用 Termux 时要注入它的库路径", termux.contains("export LD_LIBRARY_PATH="))
        assertTrue("仍然先净化", termux.contains("unset LD_LIBRARY_PATH LD_PRELOAD;"))
    }

    @Test
    fun `non root keeps the legacy behavior`() {
        // 非 root 路径行为不变：不 unset，Termux 库路径照旧（存在才挂）
        val legacy = buildPreparedCommand(
            privateBinPath = "/data/data/com.x/files/bin",
            basePathValue = "/data/data/com.x/files/bin:\$PATH",
            command = "python3 -V",
        )
        assertFalse(legacy.contains("unset LD_LIBRARY_PATH"))
        assertTrue(legacy.contains("export LD_LIBRARY_PATH="))
        assertTrue(legacy.startsWith("mkdir -p /data/data/com.x/files/bin"))
    }

    @Test
    fun `flags default to legacy behavior for old callers`() {
        // 旧调用（3 个参数）保持原样：不净化 + 挂 Termux 库路径（兼容 ShellPreparedCommandTest 的语义）
        val a = buildPreparedCommand("/x/bin", "/x/bin:\$PATH", "python3 -V")
        val b = buildPreparedCommand("/x/bin", "/x/bin:\$PATH", "python3 -V", clearLinker = false, injectTermuxLib = true)
        assertEquals(a, b)
    }
}
