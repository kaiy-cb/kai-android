package com.mobileagent.guides

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guide Pack 纯逻辑回归（商业化防拆包的基础）：
 * sha256 校验、JSON 结构校验/清洗、渲染模板、缺失兜底。
 */
class GuidePackCodecTest {

    private val sampleJson = """
        {
          "playbooks": [
            {"id": "reverse-apk", "title": "T1", "whenToUse": "W1",
             "steps": ["s1", "s2"], "tools": ["apk_analyze"], "redLines": ["r1"]},
            {"id": "game-reverse", "title": "T2", "steps": ["s3"]}
          ],
          "caseTemplate": {
            "summaryHeading": "## 摘要X",
            "conclusionHeading": "## 结论X",
            "riskHeading": "## 风险X",
            "evidenceHeading": "## 证据X",
            "footer": "F"
          },
          "domainHints": [{"label": "前端", "text": "HINT"}],
          "toolHints": {"playbook": {"header": "## {title}", "catalog_line": "- {id} {title}"}}
        }
    """.trimIndent()

    private fun sampleSha(json: String = sampleJson): String = GuidePackCodec.sha256Hex(json)

    // ---------------------------------------------------------------- sha256

    @Test
    fun `sha256 matches known vectors`() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", GuidePackCodec.sha256Hex("abc"))
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            GuidePackCodec.sha256Hex(""),
        )
        // 中文按 UTF-8 字节计算（与服务端 $security.sha256 同口径）
        assertEquals(64, GuidePackCodec.sha256Hex("中文文案").length)
    }

    // ---------------------------------------------------------------- 校验

    @Test
    fun `verify accepts a well formed pack with matching sha`() {
        val payload = GuidePackCodec.verify(sampleJson, sampleSha())
        assertNotNull(payload)
        assertEquals(2, payload!!.playbooks.size)
        assertEquals("T1", payload.playbooks[0].title)
        assertEquals("HINT", payload.domainHint("前端"))
        assertEquals("## 摘要X", payload.caseTemplate.summaryHeading)
        assertEquals("## {title}", payload.toolHint("playbook", "header"))
    }

    @Test
    fun `verify rejects sha mismatch blank or malformed sha`() {
        assertNull(GuidePackCodec.verify(sampleJson, "0".repeat(64)))
        assertNull(GuidePackCodec.verify(sampleJson, ""))
        assertNull(GuidePackCodec.verify(sampleJson, "not-a-sha"))
        assertNull(GuidePackCodec.verify(sampleJson, sampleSha().uppercase().dropLast(1)))
        // 内容被改一个字节 → sha 不符
        val tampered = sampleJson.replace("T1", "T1!")
        assertNull(GuidePackCodec.verify(tampered, sampleSha()))
    }

    @Test
    fun `verify rejects null blank and oversized content`() {
        assertNull(GuidePackCodec.verify(null, sampleSha()))
        assertNull(GuidePackCodec.verify("", sampleSha()))
        val huge = "x".repeat(GuidePackCodec.MAX_GUIDE_JSON_CHARS + 1)
        assertNull(GuidePackCodec.verify(huge, GuidePackCodec.sha256Hex(huge)))
    }

    // ---------------------------------------------------------------- 结构校验/清洗

    @Test
    fun `parse rejects invalid json or wrong field types`() {
        assertNull(GuidePackCodec.parse("not json"))
        assertNull(GuidePackCodec.parse("[]"))
        assertNull(GuidePackCodec.parse("""{"playbooks": "oops"}"""))
        assertNull(GuidePackCodec.parse("""{"domainHints": [{"label": 1, "text": true}]}"""))
        // 完全空包 = 不可用（不能拿空包覆盖旧缓存）
        assertNull(GuidePackCodec.parse("{}"))
        assertNull(GuidePackCodec.parse("""{"playbooks": [], "domainHints": []}"""))
    }

    @Test
    fun `parse ignores unknown keys and sanitizes entries`() {
        val json = """
            {
              "unknownTop": 1,
              "playbooks": [
                {"id": " A ", "title": " T ", "steps": [" s1 ", ""], "unknown": true},
                {"id": "a", "title": "dup"},
                {"id": "", "title": "no id"},
                {"id": "b", "title": "  "}
              ],
              "domainHints": [
                {"label": " 前端 ", "text": " ok "},
                {"label": "前端", "text": "dup"},
                {"label": "", "text": "x"}
              ],
              "toolHints": {"BAD GROUP!": {"x": "y"}, "Group_A": {"K-1": " v "}}
            }
        """.trimIndent()
        val payload = GuidePackCodec.parse(json)!!
        assertEquals(1, payload.playbooks.size) // 重复/无效 id 被过滤
        assertEquals("a", payload.playbooks[0].id)
        assertEquals("T", payload.playbooks[0].title)
        assertEquals(listOf("s1"), payload.playbooks[0].steps)
        assertEquals(1, payload.domainHints.size)
        assertEquals("前端", payload.domainHints[0].label)
        assertEquals("ok", payload.domainHints[0].text)
        // 非法 group 名（空格/感叹号）被拒；合法 group 名小写化，文案值去除首尾空白
        assertNull(payload.toolHints["bad group!"])
        assertEquals("v", payload.toolHints["group_a"]?.get("k-1"))
    }

    @Test
    fun `sanitize caps overlong text`() {
        val longText = "字".repeat(10_000)
        val payload = GuidePackCodec.parse(
            """{"playbooks":[{"id":"x","title":"t","steps":["$longText"]}],"domainHints":[{"label":"l","text":"$longText"}]}""",
        )!!
        assertTrue(payload.playbooks[0].steps[0].length <= 8_000)
        assertTrue(payload.domainHints[0].text.length <= 8_000)
    }

    // ---------------------------------------------------------------- 渲染/兜底

    @Test
    fun `render playbook fills cloud templates`() {
        val p = Playbook(
            id = "reverse-apk",
            title = "标题",
            whenToUse = "时机",
            steps = listOf("第一步", "第二步"),
            tools = listOf("apk_analyze", "case_finish"),
            redLines = listOf("红线一"),
        )
        val templates = mapOf(
            "header" to "## {title}（{id}）",
            "usage" to "适用：{when}",
            "steps" to "步骤：",
            "tools" to "工具：{tools}",
            "redlines" to "红线：",
            "closing" to "结束语",
        )
        val text = GuidePackCodec.renderPlaybook(p, templates)
        assertTrue(text.contains("## 标题（reverse-apk）"))
        assertTrue(text.contains("适用：时机"))
        assertTrue(text.contains("1. 第一步"))
        assertTrue(text.contains("工具：apk_analyze、case_finish"))
        assertTrue(text.contains("- 红线一"))
        assertTrue(text.contains("结束语"))
    }

    @Test
    fun `render without templates uses neutral fallbacks`() {
        val p = Playbook(id = "x", title = "标题X", steps = listOf("s1"), tools = listOf("t1"), redLines = listOf("r1"))
        val text = GuidePackCodec.renderPlaybook(p, emptyMap())
        assertTrue(text.contains("## 标题X"))
        assertFalse("兜底不能带业务文案", text.contains("红线：") || text.contains("最后："))
        assertTrue(text.contains("s1"))
        // catalog 行兜底也只有 id/标题
        assertEquals("- x：标题X", GuidePackCodec.renderCatalogLine(p, emptyMap()))
    }

    @Test
    fun `case template resolves blank fields with neutral fallback`() {
        val resolved = CaseTemplate(summaryHeading = "## 云端").resolved()
        assertEquals("## 云端", resolved.summaryHeading)
        assertEquals(CaseTemplate.FALLBACK.conclusionHeading, resolved.conclusionHeading)
        assertEquals(CaseTemplate.FALLBACK.evidenceHeading, resolved.evidenceHeading)
        assertTrue(CaseTemplate.FALLBACK.summaryHeading.isNotBlank())
        assertFalse(CaseTemplate.FALLBACK.footer.contains("案件工作台"))
    }
}
