package com.mobileagent.frida

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 检测点汇总（体检报告的核心：按类别统计"查了什么、命中几次"）。 */
class DetectionSummaryTest {

    @Test
    fun `groups hits by category`() {
        val events = listOf(
            """{"tpl":"detect-audit","event":"check","data":{"check":"root:file_exists","hit":true,"extra":"/system/xbin/su"}}""",
            """{"tpl":"detect-audit","event":"check","data":{"check":"root:file_exists","hit":true,"extra":"/sbin/su"}}""",
            """{"tpl":"detect-audit","event":"check","data":{"check":"frida:maps","hit":true,"extra":"gum-js-loop"}}""",
            """{"tpl":"detect-audit","event":"check","data":{"check":"debug:isDebuggerConnected","hit":false}}""",
        )
        val findings = DetectionSummary.fromEvents(events)
        assertEquals(3, findings.size)
        val root = findings.first { it.check == "root:file_exists" }
        assertEquals(2, root.hits)
        val text = DetectionSummary.render(findings)
        assertTrue(text.contains("Root 检测"))
        assertTrue(text.contains("Frida 检测"))
        assertTrue(text.contains("调试检测"))
        assertTrue(text.contains("2 次"))
    }

    @Test
    fun `ignores non detection templates and bad json`() {
        val events = listOf(
            """{"tpl":"java-hook","event":"return","data":{}}""",
            "not json",
            """{"tpl":"detect-audit","event":"check","data":{}}""",
        )
        assertTrue(DetectionSummary.fromEvents(events).isEmpty())
    }

    @Test
    fun `empty findings reported honestly`() {
        assertTrue(DetectionSummary.render(emptyList()).contains("未发现"))
    }
}
