package com.mobileagent.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolExposureTest {

    private val uiTools = setOf("tap", "swipe", "screenshot", "dump_screen", "input_text")
    private val memoryTools = setOf("remember_preference", "memory_write")
    private val backDisplayTools = setOf("backdisplay_open", "backdisplay_screenshot")

    @Test
    fun memoryToolsHiddenWhenOff() {
        memoryTools.forEach { name ->
            assertFalse(name, ToolExposure.isVisible(name, uiTools, uiUsable = true, memoryTools, memoryOn = false))
            assertTrue(name, ToolExposure.isVisible(name, uiTools, uiUsable = true, memoryTools, memoryOn = true))
        }
    }

    @Test
    fun uiToolsHiddenWhenNoChannel() {
        uiTools.forEach { name ->
            assertFalse(name, ToolExposure.isVisible(name, uiTools, uiUsable = false, memoryTools, memoryOn = false))
        }
    }

    @Test
    fun uiToolsVisibleWhenChannelUsable() {
        uiTools.forEach { name ->
            assertTrue(name, ToolExposure.isVisible(name, uiTools, uiUsable = true, memoryTools, memoryOn = false))
        }
    }

    @Test
    fun nonUiToolsAlwaysVisible() {
        listOf("run_shell", "read_file", "write_file", "web_search", "todo_write").forEach { name ->
            assertTrue(name, ToolExposure.isVisible(name, uiTools, uiUsable = false, memoryTools, memoryOn = false))
        }
    }

    // ── 后台虚拟屏实验开关（2026-11-01 审计 P2-1）─────────────────────────────

    @Test
    fun backDisplayToolsHiddenWhenExperimentalSwitchOff() {
        // 默认关闭（SettingsRepository.backgroundAppVerify=false）→ 每轮 schema 里不该再有这两个
        backDisplayTools.forEach { name ->
            assertFalse(
                name,
                ToolExposure.isVisible(name, uiTools, uiUsable = true, memoryTools, memoryOn = false, backgroundVerifyOn = false),
            )
        }
    }

    @Test
    fun backDisplayToolsVisibleWhenExperimentalSwitchOn() {
        backDisplayTools.forEach { name ->
            assertTrue(
                name,
                ToolExposure.isVisible(name, uiTools, uiUsable = true, memoryTools, memoryOn = false, backgroundVerifyOn = true),
            )
        }
    }

    @Test
    fun backDisplayFilterDoesNotTouchOtherTools() {
        listOf("run_shell", "read_file", "tap", "browser_open", "accept_check", "preview_html").forEach { name ->
            assertTrue(
                "开关只影响后台虚拟屏工具，$name 不应被牵连",
                ToolExposure.isVisible(name, uiTools, uiUsable = true, memoryTools, memoryOn = false, backgroundVerifyOn = false),
            )
        }
    }

    @Test
    fun exposureDefaultsKeepOldBehaviorWhenSwitchNotPassed() {
        // 没接开关的调用方（旧代码/测试）行为不变：默认 backgroundVerifyOn = true。
        backDisplayTools.forEach { name ->
            assertTrue(name, ToolExposure.isVisible(name, uiTools, uiUsable = true, memoryTools, memoryOn = false))
        }
    }

    @Test
    fun backgroundVerifyToolsListMatchesCatalogAlwaysExposed() {
        // 暴露层过滤的名字必须真的在常驻集合里（否则过滤没有意义，说明常量写错/改漏）
        backDisplayTools.forEach { name ->
            assertTrue("$name 应在 ToolCatalog.ALWAYS_EXPOSED 里", name in ToolCatalog.ALWAYS_EXPOSED)
        }
        assertTrue(ToolExposure.BACKGROUND_VERIFY_TOOLS.containsAll(backDisplayTools))
    }
}
