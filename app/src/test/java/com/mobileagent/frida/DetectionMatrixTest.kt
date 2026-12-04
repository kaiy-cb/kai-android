package com.mobileagent.frida

import com.mobileagent.data.repo.AgentPack
import com.mobileagent.data.repo.CloudPackStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 检测面矩阵 + MASVS 映射：把散点事件变成专业报告结构。 */
class DetectionMatrixTest {

    @After
    fun tearDown() {
        CloudPackStore.clear()
    }

    private fun finding(check: String, hits: Int, detail: String = "") =
        DetectionSummary.Finding(check = check, hits = hits, detail = detail)

    @Test
    fun `maps findings to areas and marks hits`() {
        val rows = DetectionMatrix.evaluate(
            listOf(
                finding("root:file_exists", 2, "/system/xbin/su"),
                finding("debug:isDebuggerConnected", 1, "true"),
                finding("frida:maps", 1, "gum-js-loop"),
            ),
        )
        assertEquals(DetectionMatrix.areas.size, rows.size)
        val root = rows.first { it.area.id == "root" }
        assertEquals("命中 ×2", root.status)
        assertTrue(root.evidence.contains("su"))
        val emu = rows.first { it.area.id == "emulator" }
        assertEquals("未探测", emu.status)
        assertTrue(!emu.probed)
    }

    @Test
    fun `render keeps the report structure without cloud text`() {
        // 断网/未登录：MASVS 与"怎么探"的正文拿不到 → 仍要出完整 12 行表格，只是补 "—"
        val rows = DetectionMatrix.evaluate(listOf(finding("root:prop", 1, "ro.build.tags")))
        val text = DetectionMatrix.render(rows)
        assertTrue(text.contains("Root/超级用户检测"))
        assertTrue(text.contains("未探测"))
        assertTrue(text.contains("不代表目标没有该检测"))
        assertTrue("离线时用占位符而不是空表", text.contains("—"))
        assertFalse("没有云端正文就不该出现 MASVS 编号", text.contains("MASVS-"))
    }

    @Test
    fun `render uses cloud masvs and probe knowledge`() {
        CloudPackStore.install(
            AgentPack(
                version = 1,
                texts = mapOf(
                    "domain.detection_matrix" to
                        """{"root":{"masvs":"MASVS-RESILIENCE-1","howToProbe":"File.exists / Runtime.exec"}}""",
                ),
            ),
        )
        val rows = DetectionMatrix.evaluate(listOf(finding("root:prop", 1, "ro.build.tags")))
        val text = DetectionMatrix.render(rows)
        assertTrue("云端 MASVS 编号要进表", text.contains("MASVS-RESILIENCE-1"))
        assertTrue("云端「怎么探」要进表", text.contains("File.exists"))
        // 云端只覆盖 root 一类：其余仍要能渲染，不能整表变空
        assertTrue(text.contains("模拟器检测"))
        assertTrue(text.contains("未探测"))
    }

    @Test
    fun `summarize lists hits and unprobed`() {
        val rows = DetectionMatrix.evaluate(listOf(finding("tamper:signature", 1, "getPackageInfo")))
        val summary = DetectionMatrix.summarize(rows)
        assertTrue(summary.contains("命中 1 类"))
        assertTrue(summary.contains("篡改/重打包检测"))
        assertTrue(summary.contains("未探测"))
    }

    @Test
    fun `unknown findings do not become probed`() {
        val rows = DetectionMatrix.evaluate(listOf(finding("weird:check", 3)))
        assertTrue(rows.none { it.probed })
    }
}
