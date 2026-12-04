package com.mobileagent.execution

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「准备命令」拼装顺序的回归：PATH 由（App 工具箱 → 系统）打底，第三方环境目录
 * （如 Termux，存在才追加）**排在末尾**——只起"缺什么补什么"的作用，绝不改变系统命令的解析优先级。
 */
class ShellPreparedCommandTest {

    private val prepared = buildPreparedCommand(
        privateBinPath = "/data/data/com.x/files/bin",
        basePathValue = "/data/data/com.x/files/bin:\$PATH",
        command = "python3 -V",
    )

    @Test
    fun keepsPrivateToolboxFirstAndSystemPathSecond() {
        assertTrue(prepared.contains("export PATH=/data/data/com.x/files/bin:\$PATH;"))
    }

    @Test
    fun appendsThirdPartyEnvAfterSystemPath() {
        // 关键：第三方目录追加在 $PATH **之后**（"$PATH:$d"），不是之前
        assertTrue(
            "Termux 路径应追加在末尾",
            prepared.contains("export PATH=\"\$PATH:\$d\""),
        )
        assertTrue(
            "要探测 Termux 目录",
            prepared.contains("/data/data/com.termux/files/usr/bin"),
        )
    }

    @Test
    fun probesDirectoryExistenceBeforeAppending() {
        assertTrue("不存在就不追加（[ -d ] 守卫）", prepared.contains("[ -d \"\$d\" ]"))
    }

    @Test
    fun fallsBackToInitNamespaceWhenDirInvisible() {
        // 真机取证：App 的 root 挂载命名空间与全局不同（/data/data/com.termux 在 App 命名空间
        // 看不见、全局才看得见）。当前命名空间不可见时，回退 /proc/1/root 前缀。
        assertTrue("要有 /proc/1/root 回退分支", prepared.contains("elif [ -d \"/proc/1/root\$d\" ]"))
        assertTrue(
            "回退分支也要把 /proc/1/root 前缀加进 PATH",
            prepared.contains("export PATH=\"\$PATH:/proc/1/root\$d\""),
        )
        // 真机二连修：Termux 二进制 RUNPATH 指向全局 lib 路径，不挂 LD_LIBRARY_PATH 会
        // "which 找得到、一执行就 CANNOT LINK EXECUTABLE"
        assertTrue("回退分支要挂 LD_LIBRARY_PATH", prepared.contains("LD_LIBRARY_PATH"))
        assertTrue(
            "lib 目录用 /proc/1/root 前缀",
            prepared.contains("/proc/1/root\$d/../lib"),
        )
    }

    @Test
    fun commandComesLast() {
        assertTrue(prepared.trimEnd().endsWith("python3 -V"))
    }

    @Test
    fun ensuresToolboxDirectoryExists() {
        assertTrue(prepared.startsWith("mkdir -p /data/data/com.x/files/bin"))
    }

    @Test
    fun systemCommandsClearThirdPartyLinkerEnvironment() {
        val system = buildSystemCommand("screencap -p /tmp/screen.png")
        assertTrue(system.startsWith("unset LD_LIBRARY_PATH LD_PRELOAD;"))
        assertTrue(system.contains("PATH=/system/bin"))
        assertTrue(!system.contains("/data/data/com.termux"))
        assertTrue(system.endsWith("screencap -p /tmp/screen.png"))
    }

    @Test
    fun thirdPartyListIsNonEmptyAndAbsolute() {
        assertEquals(1, THIRD_PARTY_BIN_DIRS.size)
        assertTrue(THIRD_PARTY_BIN_DIRS.all { it.startsWith("/") })
    }
}
