package com.mobileagent.tools.shell

import org.junit.Test

class RiskDiagTest {
    @Test
    fun diag() {
        listOf(
            "ls -la /sdcard/Download",
            "cat /sdcard/a.txt",
            "find /sdcard -name '*.jpg'",
            "grep -r hello /sdcard/Documents",
            "getprop ro.build.version.release",
            "whoami",
            "df -h",
            "du -sh /sdcard/Download",
            "am start -n com.android.settings/.Settings",
            "mkdir -p /sdcard/Projects/demo",
            "mv /sdcard/a.txt /sdcard/b.txt",
            "cp -r /sdcard/a /sdcard/b",
        ).forEach { println("DIAG[" + it + "] = " + CommandRisk.assess(it).level + " / " + CommandRisk.assess(it).reason) }
    }
}
