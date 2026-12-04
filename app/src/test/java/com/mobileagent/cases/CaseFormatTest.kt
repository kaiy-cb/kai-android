package com.mobileagent.cases

import com.mobileagent.guides.CaseTemplate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 案件工作台的纯格式逻辑：目录名安全化、报告渲染。
 *
 * 防拆包（2026-10-26）：报告标题文案来自云端 Guide Pack（[CaseTemplate]），
 * 未加载时用极简中性模板——本地测试必须锁死"兜底里不含业务文案"。
 */
class CaseFormatTest {

    @Test
    fun `safeName keeps readable characters and strips separators`() {
        assertEquals("超自然行动组_1.2.3_分析", CaseFormat.safeName("超自然行动组 1.2.3 分析"))
        assertEquals("case", CaseFormat.safeName("   "))
        assertTrue(CaseFormat.safeName("a/b\\c:d*e").none { it in "/\\:*?\"<>|" })
    }

    @Test
    fun `caseId starts with timestamp and readable name`() {
        val id = CaseFormat.caseId(1_700_000_000_000L, "demo case")
        assertTrue(id.startsWith("20231"))
        assertTrue(id.endsWith("-demo_case"))
    }

    @Test
    fun `report uses cloud template headings when loaded`() {
        val meta = CaseMeta("20260101-120000-x", "样本分析", "reverse", 1L, "/sdcard/x.apk")
        val evidence = listOf(
            CaseEvidence(2L, "artifact", "样本 APK", "路径：/sdcard/x.apk", "/sdcard/x.apk", "abc123", 1234L),
            CaseEvidence(3L, "finding", "发现 SSL pinning", "证书校验在 okhttp3"),
        )
        val template = CaseTemplate(
            summaryHeading = "## 结论摘要",
            conclusionHeading = "## 结论 / 建议",
            riskHeading = "## 风险等级",
            evidenceHeading = "## 证据链（按时间顺序）",
            footer = "由案件工作台自动生成。",
        )
        val report = CaseFormat.renderReport(
            meta, evidence, "做了静态分析", "存在 pinning", "中", 4L, template,
        )
        assertTrue(report.contains("# 样本分析（reverse）"))
        assertTrue(report.contains("## 结论摘要"))
        assertTrue(report.contains("## 结论 / 建议"))
        assertTrue(report.contains("## 风险等级"))
        assertTrue(report.contains("## 证据链（按时间顺序）"))
        assertTrue(report.contains("由案件工作台自动生成。"))
        assertTrue(report.contains("| 2 |"))
        assertTrue(report.contains("SHA-256: `abc123`"))
        assertTrue(report.contains("证据条数：2"))
    }

    @Test
    fun `missing template falls back to neutral headings without business copy`() {
        val meta = CaseMeta("id", "n", "general", 0L)
        val report = CaseFormat.renderReport(meta, emptyList(), "", "", "", 0L)
        // 中性标题（只有通用词）
        assertTrue(report.contains(CaseTemplate.FALLBACK.summaryHeading))
        assertTrue(report.contains(CaseTemplate.FALLBACK.evidenceHeading))
        // 不含业务文案/领域流程/旧模板文案
        assertFalse(report.contains("结论摘要"))
        assertFalse(report.contains("证据链"))
        assertFalse(report.contains("风险等级"))
        assertFalse(report.contains("案件工作台自动生成"))
        // 空字段与空证据仍有明确占位
        assertTrue(report.contains("（未填写）"))
        assertTrue(report.contains("（无）"))
    }

    @Test
    fun `blank template fields are resolved field by field`() {
        val partial = CaseTemplate(summaryHeading = "## 云端摘要")
        val resolved = partial.resolved()
        assertEquals("## 云端摘要", resolved.summaryHeading)
        assertEquals(CaseTemplate.FALLBACK.conclusionHeading, resolved.conclusionHeading)
    }
}
