package com.mobileagent.tools.verify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 验收报告（D 批交付物）。
 *
 * 报告是给**人和客户**看的，所以这里锁的是"能不能看懂、会不会骗人"：
 * 通过/失败/跳过必须分得清，没验的项不能算通过，限制必须写明白。
 */
class AcceptanceReportTest {

    private fun passed(title: String) = CheckResult.pass(title, "ok")
    private fun failed(title: String) = CheckResult.fail(title, "文档宽 1200 / 视口 390")
    private fun skipped(title: String) = CheckResult.skip(title, "无 root，读不到系统日志")

    @Test
    fun summarizeCountsThreeKindsSeparately() {
        val checks = listOf(passed("a"), passed("b"), failed("c"), skipped("d"))
        assertEquals("通过 2 / 失败 1 / 跳过 1", AcceptanceReport.summarize(checks))
        // 空结果也给出确定文案（不要出现 "null" 或空白）
        assertEquals("通过 0 / 失败 0 / 跳过 0", AcceptanceReport.summarize(emptyList()))
    }

    @Test
    fun fileNameIsSortableAndCarriesKind() {
        assertEquals("验收-20261029-165500-web.md", AcceptanceReport.fileName(TaskKind.WEB, "20261029-165500"))
        assertEquals("验收-20261029-165500-game.md", AcceptanceReport.fileName(TaskKind.GAME, "20261029-165500"))
    }

    @Test
    fun reportLeadsWithVerdictAndListsEveryCheck() {
        val checks = listOf(passed("控制台无 error"), failed("无横向溢出"), skipped("没有崩溃"))
        val md = AcceptanceReport.render(
            kind = TaskKind.WEB,
            checks = checks,
            generatedAt = "2026-10-29 16:55:00",
            extras = listOf("页面：http://127.0.0.1:8080/"),
        )
        assertTrue(md.startsWith("# 验收报告 · 网页/前端"))
        assertTrue("要有结论", md.contains("结论：❌ 未通过"))
        assertTrue("要有计数", md.contains("通过 1 / 失败 1 / 跳过 1"))
        assertTrue("要有证据", md.contains("页面：http://127.0.0.1:8080/"))
        // 每一项都要出现在表格里（含跳过的）
        assertTrue(md.contains("控制台无 error"))
        assertTrue(md.contains("无横向溢出"))
        assertTrue(md.contains("没有崩溃"))
        // 失败项要单列"必须整改"，跳过项单列说明
        assertTrue(md.contains("## 必须整改"))
        assertTrue(md.contains("## 没条件验的项（不算通过）"))
        // 诚实边界必须写明（否则报告会让人误以为"全自动验收了美观"）
        assertTrue(md.contains("美观"))
        assertTrue(md.contains("无法机器判定"))
    }

    @Test
    fun allSkippedIsNotAPass() {
        val md = AcceptanceReport.render(
            TaskKind.APP,
            listOf(skipped("没有崩溃"), skipped("没有 ANR")),
            "2026-10-29 16:55:00",
        )
        assertTrue("全跳过必须判未通过（不能冒充验过了）", md.contains("结论：❌ 未通过"))
        assertFalse(md.contains("## 必须整改"))
    }

    @Test
    fun passedReportSaysPassedAndHasNoFixSection() {
        val md = AcceptanceReport.render(
            TaskKind.SCRIPT,
            listOf(passed("命令退出码为 0")),
            "2026-10-29 16:55:00",
        )
        assertTrue(md.contains("结论：✅ 通过"))
        assertFalse("没有失败项就不该有整改清单", md.contains("## 必须整改"))
    }

    @Test
    fun tableCellsAreEscapedSoMarkdownDoesNotBreak() {
        val md = AcceptanceReport.render(
            TaskKind.WEB,
            listOf(CheckResult.fail("选择器 a|b", "detail 里有\n换行与 | 竖线")),
            "2026-10-29 16:55:00",
        )
        // 竖线要转义、换行要压平，否则表格渲染会错位
        assertTrue(md.contains("a\\|b"))
        assertTrue(md.contains("换行与 \\| 竖线"))
        assertTrue("换行不能留在单元格里", !md.contains("detail 里有\n换行"))
    }
}
