package com.mobileagent.data.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkillParserTest {

    @Test
    fun `parses codex style frontmatter skill`() {
        val raw = """
            ---
            name: pdf-processing
            description: Use this when the user works with PDF files
            ---

            # PDF Processing

            1. First check the file exists.
            2. Then extract the text.
        """.trimIndent()
        val parsed = SkillRepository.parseSkillBlock(raw)
        assertNotNull(parsed)
        val (name, description, content) = parsed!!
        assertEquals("pdf-processing", name)
        assertEquals("Use this when the user works with PDF files", description)
        assertTrue(content.contains("# PDF Processing"))
        assertTrue(content.contains("First check the file exists"))
        // frontmatter 不应出现在正文里
        assertTrue(!content.contains("name: pdf-processing"))
    }

    @Test
    fun `falls back to heading when no frontmatter`() {
        val raw = "# 屏幕阅读\n\n读取屏幕内容并总结要点。"
        val parsed = SkillRepository.parseSkillBlock(raw)!!
        assertEquals("屏幕阅读", parsed.first)
        assertEquals("读取屏幕内容并总结要点。", parsed.second)
        assertTrue(parsed.third.contains("读取屏幕内容"))
    }

    @Test
    fun `strips quotes from yaml values`() {
        val raw = """
            ---
            name: "quoted-skill"
            description: 'single quoted'
            ---
            body text
        """.trimIndent()
        val parsed = SkillRepository.parseSkillBlock(raw)!!
        assertEquals("quoted-skill", parsed.first)
        assertEquals("single quoted", parsed.second)
    }

    @Test
    fun `returns null for blocks without name or body`() {
        assertNull(SkillRepository.parseSkillBlock(""))
        assertNull(SkillRepository.parseSkillBlock("just some text without heading"))
    }

    @Test
    fun `splits multiple skills by triple equals`() {
        val raw = """
            # Skill A
            content A

            ===

            # Skill B
            content B
        """.trimIndent()
        val blocks = SkillRepository.splitSkillBlocks(raw)
        assertEquals(2, blocks.size)
        assertTrue(blocks[0].contains("Skill A"))
        assertTrue(blocks[1].contains("Skill B"))
    }

    @Test
    fun `single skill stays one block`() {
        val blocks = SkillRepository.splitSkillBlocks("# Only one\ncontent")
        assertEquals(1, blocks.size)
    }

    @Test
    fun `frontmatter without body still returns content when heading present`() {
        val raw = """
            ---
            name: minimal
            ---
            # Minimal
            do the thing
        """.trimIndent()
        val parsed = SkillRepository.parseSkillBlock(raw)!!
        assertEquals("minimal", parsed.first)
        assertTrue(parsed.third.contains("do the thing"))
    }

    @Test
    fun `name is capped at reasonable length`() {
        val longName = "x".repeat(80)
        val parsed = SkillRepository.parseSkillBlock("# $longName\nbody")!!
        assertTrue(parsed.first.length <= 40)
    }

    /**
     * 2026-10-29 真机内测 bug：`description: |`（YAML 块标量）被解析成字面量 "|"。
     * 真实案例：内置 `code-degunker` 技能在列表里显示为「|」，注入提示词也是「|」。
     */
    @Test
    fun `block scalar description is folded into text not a pipe`() {
        val raw = """
            ---
            name: code-degunker
            description: |
              Identify and fix AI-generated code anti-patterns:
              incomplete implementations, TODO placeholders, over-engineering.
            compatibility: Created for Zo Computer
            metadata:
              author: skeletorjs
            ---

            # Code Degunker
            body here
        """.trimIndent()
        val (name, description, content) = SkillRepository.parseSkillBlock(raw)!!
        assertEquals("code-degunker", name)
        // 不能是 "|"；要把缩进续行拼起来
        assertTrue("描述不能是竖线：$description", description != "|")
        assertTrue("描述要包含正文：$description", description.contains("Identify and fix"))
        assertTrue("描述要包含续行：$description", description.contains("TODO placeholders"))
        // 后面的其它 frontmatter 字段不能混进描述
        assertTrue("不能被后面的 key 污染：$description", !description.contains("skeletorjs"))
        assertTrue(content.contains("# Code Degunker"))
    }

    @Test
    fun `folded scalar joins lines with spaces`() {
        val raw = """
            ---
            name: folded
            description: >
              first line
              second line
            ---
            body
        """.trimIndent()
        val parsed = SkillRepository.parseSkillBlock(raw)!!
        assertEquals("first line second line", parsed.second)
    }

    @Test
    fun `quoted single line description still works`() {
        val raw = """
            ---
            name: quoted
            description: "a quoted description"
            ---
            body
        """.trimIndent()
        assertEquals("a quoted description", SkillRepository.parseSkillBlock(raw)!!.second)
    }
}
