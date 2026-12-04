package com.mobileagent.tools.apk

import org.junit.Assert.assertTrue
import org.junit.Test

/** 重打包/脱壳命令顺序（错了会白跑，直接锁住）。 */
class RepackLabTest {

    @Test
    fun `baseline runs apktool decode then build then sign then verify`() {
        val cmds = RepackLab.baselineCommands("/sdcard/KAI/cases/x/lab", "/sdcard/Download/a b.apk")
        val joined = cmds.joinToString("\n")
        assertTrue(joined.indexOf("apktool d") < joined.indexOf("apktool b"))
        assertTrue(joined.indexOf("apktool b") < joined.indexOf("keytool -genkeypair"))
        assertTrue(joined.indexOf("apksigner sign") < joined.indexOf("apksigner verify"))
        assertTrue(joined.contains("'/sdcard/Download/a b.apk'"))
    }

    @Test
    fun `unpack installs frida-dexdump and writes to dex dir`() {
        val cmds = RepackLab.unpackCommands("/work", "com.example.app").joinToString("\n")
        // Ubuntu 24.04（PEP 668）：不带 --break-system-packages 会拒装（真机取证 2026-11-16）
        assertTrue(cmds.contains("pip3 install -q --break-system-packages frida-dexdump"))
        assertTrue(cmds.contains("frida-dexdump -H 127.0.0.1:27042"))
        assertTrue(cmds.contains("-o dex"))
    }
}
