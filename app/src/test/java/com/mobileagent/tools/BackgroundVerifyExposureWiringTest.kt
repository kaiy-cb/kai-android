package com.mobileagent.tools

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 接线守卫（2026-11-01 审计 P2-1）：后台虚拟屏实验开关关闭时，
 * `backdisplay_open` / `backdisplay_screenshot` 不能只靠"工具层硬拒"，还要**从每轮工具 schema 里消失**。
 *
 * 纯逻辑单测（ToolExposureTest）只能证明过滤函数本身；这里读源码钉死"真的接进了 defs()"——
 * 仓库里已有同类先例（SpawnAgentsTimeoutWiringTest / EvidenceGateWiringTest）：
 * 只改纯逻辑不接线 = 生产不生效，单测还全绿。
 */
class BackgroundVerifyExposureWiringTest {

    @Test
    fun toolRegistryDefsReadsBackgroundAppVerifySwitch() {
        val src = source("tools/ToolRegistry.kt")
        assertTrue(
            "defs() 必须读 settings.backgroundAppVerify 参与暴露过滤",
            src.contains("backgroundAppVerify"),
        )
        assertTrue(
            "defs() 必须把开关传给 ToolExposure.isVisible（否则过滤函数永远为默认 true）",
            src.contains("backgroundVerifyOn = backgroundVerifyOn"),
        )
    }

    @Test
    fun exposureFilterCoversBothAlwaysExposedBackDisplayTools() {
        val src = source("tools/ToolExposure.kt")
        assertTrue("ToolExposure 必须声明后台虚拟屏开关的工具集合", src.contains("BACKGROUND_VERIFY_TOOLS"))
        assertTrue(src.contains("\"backdisplay_open\""))
        assertTrue(src.contains("\"backdisplay_screenshot\""))
        assertTrue(
            "isVisible 必须按开关返回可见性",
            src.contains("if (name in backgroundVerifyTools) return backgroundVerifyOn"),
        )
    }

    @Test
    fun toolsStayAlwaysExposedSoSwitchIsTheOnlyControl() {
        // 若有人把这两个名字从 ALWAYS_EXPOSED 删掉，开关过滤就变成空操作（也说明改了暴露语义），
        // 这条断言让改动者必须同步想清楚。
        val src = source("tools/ToolCatalog.kt")
        assertTrue(src.contains("\"backdisplay_open\""))
        assertTrue(src.contains("\"backdisplay_screenshot\""))
        assertTrue(src.contains("ALWAYS_EXPOSED"))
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
