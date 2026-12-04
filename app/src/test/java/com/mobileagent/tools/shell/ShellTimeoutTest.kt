package com.mobileagent.tools.shell

import org.junit.Assert.assertEquals
import org.junit.Test

/** 性能修复（2026-10-19）：模型忘填 timeout_ms 时，长命令不能再被 60s 默认值拦腰砍断。 */
class ShellTimeoutTest {

    @Test fun `slow commands get a longer default timeout`() {
        listOf(
            "cd /sdcard/proj && gradle assembleDebug",
            "clang++ -std=c++17 -o demo main.cpp",
            "cmake .. && ninja",
            "git clone https://github.com/ocornut/imgui",
            "python3 -m pip install requests",
            "apt-get install -y python3",
        ).forEach { assertEquals(it, 180_000, ShellTools.defaultTimeoutMs(it)) }
    }

    @Test fun `quick commands keep the 60s default`() {
        listOf(
            "ls -la /sdcard",
            "cat /sdcard/a.txt",
            "ps -A | grep python",
            "getprop ro.product.model",
        ).forEach { assertEquals(it, 60_000, ShellTools.defaultTimeoutMs(it)) }
    }
}
