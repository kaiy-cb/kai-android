package com.mobileagent.agent

import com.mobileagent.data.db.SkillEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 多技能注入（2026-11-20 用户拍板：删掉"最多 3 个"个数限制）。
 *
 * 不限制个数，但提示词不能无上限膨胀：按字符预算展开全文，
 * 超预算的技能只列名字+说明（模型需要时再 use_skill 单独读）。
 */
class InvokedSkillsPromptTest {

    private fun skill(name: String, content: String, desc: String = "") = SkillEntity(
        id = name.hashCode().toLong(),
        name = name,
        description = desc,
        content = content,
        createdAt = 0L,
    )

    @Test
    fun `single skill keeps historical format`() {
        val text = InvokedSkillsPrompt.render(listOf(skill("frida-workflow", "正文-A")))
        assertEquals("### 本次用户调用了技能：frida-workflow（全文如下）\n正文-A", text)
    }

    @Test
    fun `unlimited count all loaded when within budget`() {
        val skills = (1..8).map { skill("s$it", "内容$it") }
        val text = InvokedSkillsPrompt.render(skills)
        assertTrue(text.contains("共 8 个"))
        for (i in 1..8) assertTrue("s$i 要展开", text.contains("内容$i"))
        assertFalse(text.contains("未展开全文"))
    }

    @Test
    fun `over budget keeps first loaded and lists the rest by name`() {
        val big = "长".repeat(200)
        val skills = (1..5).map { skill("s$it", big, desc = "说明$it") }
        val text = InvokedSkillsPrompt.render(skills, maxChars = 500)
        // 至少第一个技能全文，超出预算的只列名字+说明
        assertTrue(text.contains("【s1】"))
        assertTrue(text.contains("未展开全文"))
        assertTrue(text.contains("/s5：说明5"))
        assertFalse("超出预算的技能不应展开全文", text.contains("【s5】"))
    }

    @Test
    fun `always expands at least the first skill even if huge`() {
        val huge = "大".repeat(10_000)
        val text = InvokedSkillsPrompt.render(
            listOf(skill("huge-skill", huge), skill("small", "小")),
            maxChars = 100,
        )
        assertTrue("第一个技能必须给全文，否则用户选了等于没选", text.contains(huge))
    }
}
