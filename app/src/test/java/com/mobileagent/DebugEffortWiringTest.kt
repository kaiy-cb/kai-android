package com.mobileagent

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 调试入口「推理强度」接线守卫。
 *
 * 背景：DebugReceiver 的 extras 走一张**显式白名单**，历史上多次出现
 * “参数传了但没加进白名单 → 静默丢弃”（见 DebugReceiver.kt 的注释）。
 * 因此这里同时锁两件事：
 *   1) DebugReceiver 白名单里有 effort；
 *   2) DebugRunner 真的把 set_effort 写进 SettingsRepository.setReasoningEffort。
 */
class DebugEffortWiringTest {

    private fun source(relative: String): String {
        val candidates = listOf(
            File(relative),
            File("app/$relative"),
        )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("找不到 $relative")
    }

    @Test
    fun `debug receiver whitelists effort extra`() {
        val src = source("src/debug/java/com/mobileagent/DebugReceiver.kt")
        assertTrue(
            "DebugReceiver 的 extras 白名单必须包含 \"effort\"，否则 set_effort 的参数会被静默丢弃",
            src.contains("\"effort\""),
        )
    }

    @Test
    fun `debug runner exposes set_effort wired to settings`() {
        val src = source("src/debug/java/com/mobileagent/DebugRunner.kt")
        assertTrue("DebugRunner 必须提供 set_effort op", src.contains("\"set_effort\""))
        assertTrue(
            "set_effort 必须真的写进设置（SettingsRepository.setReasoningEffort）",
            src.contains("setReasoningEffort"),
        )
    }
}
