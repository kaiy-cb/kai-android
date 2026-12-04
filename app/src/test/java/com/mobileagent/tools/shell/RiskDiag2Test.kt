package com.mobileagent.tools.shell

import org.junit.Test

class RiskDiag2Test {
    @Test
    fun diag() {
        listOf(
            "pm set-user-restriction no_install_unknown_sources 1",
            "service call package 131 s16 com.example i32 0",
            "cmd appops set com.example RUN_IN_BACKGROUND ignore",
            "echo 1 > /sdcard/some-flag",
            "dumpsys battery",
            "chmod 644 /sdcard/x.txt",
            "chmod 777 /sdcard/x",
        ).forEach { println("DIAG2[" + it + "] = " + CommandRisk.assess(it).level) }
    }
}
