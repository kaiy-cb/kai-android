package com.mobileagent.tools.shell

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-19 环境考察事故回归：手机里明明有 AIDE Pro NDK，
 * 模型只用 which clang 就断言没有。probe_env 必须优先扫 AIDE Pro NDK / Termux 等已知位置。
 */
class EnvProbeToolTest {

    @Test fun `probe script covers aide ndk termux and sdk`() {
        val script = EnvProbeScript.probeScript()
        assertTrue(script.contains("/data/data/aidepro.top/no_backup/ndksupport-*/android-ndk-aide"))
        assertTrue(script.contains("/data/user/0/aidepro.top/no_backup/ndksupport-*/android-ndk-aide"))
        assertTrue(script.contains("ndk-build"))
        assertTrue(script.contains("com.termux/files/usr"))
        assertTrue(script.contains("/sdcard/Android/Sdk"))
        assertTrue(script.contains("FOUND_NDK"))
        // 不能硬编码 AIDE：还要有通用扫描（包名 + find NDK 目录），没有 AIDE 的设备也能找
        assertTrue(script.contains("pm list packages"))
        assertTrue(script.contains("iname '*ndk*'"))
        assertTrue(script.contains("候选之一"))
        assertFalse("§ 占位符必须已被替换", script.contains("§"))
    }
}
