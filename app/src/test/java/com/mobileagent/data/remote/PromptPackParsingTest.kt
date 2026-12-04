package com.mobileagent.data.remote

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * prompt_pack 响应解析（v45）：base_rules/extra_rules 口径不变，新增 level_rules。
 *
 * 重点锁"level_rules 坏了不能拖垮 base_rules"：
 * 缺字段/类型不对/非法 key → 空 map；只有"响应根本不是 JSON 对象"才算格式异常。
 */
class PromptPackParsingTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `parses v45 payload with four level rules`() {
        val text = """
            {"version":45,"extra_rules":"extra","base_rules":"base",
             "level_rules":{"fast":"F","standard":"S","expert":"E","auto":"A"},
             "rules_version":45,"rules_sha256":"abc"}
        """.trimIndent()
        val pack = PromptPackParsing.parse(json, text)
        assertEquals(45, pack.version)
        assertEquals("extra", pack.extraRules)
        assertEquals("base", pack.baseRules)
        assertEquals(mapOf("fast" to "F", "standard" to "S", "expert" to "E", "auto" to "A"), pack.levelRules)
    }

    @Test
    fun `missing level rules yields empty map but keeps base rules`() {
        val text = """{"version":40,"extra_rules":"e","base_rules":"旧版公共规则"}"""
        val pack = PromptPackParsing.parse(json, text)
        assertEquals("旧版公共规则", pack.baseRules)
        assertTrue("老服务端没有 level_rules → 空 map（客户端回退本地文案）", pack.levelRules.isEmpty())
    }

    @Test
    fun `illegal keys and bad value types are dropped`() {
        val text = """
            {"version":45,"base_rules":"b",
             "level_rules":{"fast":"F","evil":"x","standard":123,"expert":null,"auto":"A"}}
        """.trimIndent()
        val pack = PromptPackParsing.parse(json, text)
        assertEquals(mapOf("fast" to "F", "auto" to "A"), pack.levelRules)
    }

    @Test
    fun `level rules as non object is treated as empty`() {
        val text = """{"version":45,"base_rules":"b","level_rules":"not-an-object"}"""
        assertTrue(PromptPackParsing.parse(json, text).levelRules.isEmpty())
    }

    @Test
    fun `non json body is a format error`() {
        try {
            PromptPackParsing.parse(json, "<html>bad</html>")
            throw AssertionError("非 JSON 响应应视为格式异常")
        } catch (e: IllegalArgumentException) {
            assertTrue((e.message ?: "").isNotBlank())
        }
    }
}
