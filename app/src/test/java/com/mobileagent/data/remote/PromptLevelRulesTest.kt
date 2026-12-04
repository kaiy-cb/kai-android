package com.mobileagent.data.remote

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 云端「每档专属执行策略」level_rules（prompt_pack v45）的解析/缓存/按档读取。
 *
 * 契约：只认 fast/standard/expert/auto 四个 key，单段 ≤4000 字符；
 * 非法 key、非字符串、坏 JSON 一律忽略（**按空处理**，让客户端回退本地文案）。
 */
class PromptLevelRulesTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `parses four known keys only`() {
        val element = json.parseToJsonElement(
            """
            {"fast":"F 策略","standard":"S 策略","expert":"E 策略","auto":"A 策略",
             "unknown":"忽略我","FAST":"大小写不是契约 key"}
            """.trimIndent(),
        )
        val rules = PromptLevelRules.parseWire(element)
        assertEquals(listOf("fast", "standard", "expert", "auto"), rules.keys.toList())
        assertEquals("F 策略", rules["fast"])
        assertEquals("A 策略", rules["auto"])
        assertNull(rules["unknown"])
    }

    @Test
    fun `non string values and null element are ignored`() {
        assertTrue(PromptLevelRules.parseWire(null).isEmpty())
        assertTrue(PromptLevelRules.parseWire(json.parseToJsonElement("[]")).isEmpty())
        val mixed = json.parseToJsonElement("""{"fast":123,"standard":"S","expert":null}""")
        assertEquals(mapOf("standard" to "S"), PromptLevelRules.parseWire(mixed))
    }

    @Test
    fun `blank and whitespace values are dropped`() {
        val element = json.parseToJsonElement("""{"fast":"   ","standard":"\n S \n"}""")
        assertEquals(mapOf("standard" to "S"), PromptLevelRules.parseWire(element))
    }

    @Test
    fun `overlong rule is truncated to limit`() {
        val long = "x".repeat(PromptLevelRules.MAX_CHARS + 500)
        val element = json.parseToJsonElement("""{"expert":"$long"}""")
        val rule = PromptLevelRules.parseWire(element)["expert"].orEmpty()
        assertEquals(PromptLevelRules.MAX_CHARS, rule.length)
    }

    @Test
    fun `cache encode and decode round trips`() {
        val original = mapOf("fast" to "快", "expert" to "专", "bogus" to "非法")
        val encoded = PromptLevelRules.encode(original)
        val decoded = PromptLevelRules.decode(encoded)
        assertEquals(mapOf("fast" to "快", "expert" to "专"), decoded)
        // 空 map 也编码成 "{}"（表示"已拉过、无策略"）
        assertEquals("{}", PromptLevelRules.encode(emptyMap()))
        assertTrue(PromptLevelRules.decode("{}").isEmpty())
    }

    @Test
    fun `bad cache json decodes to empty instead of throwing`() {
        assertTrue(PromptLevelRules.decode(null).isEmpty())
        assertTrue(PromptLevelRules.decode("").isEmpty())
        assertTrue(PromptLevelRules.decode("{not json").isEmpty())
        assertTrue(PromptLevelRules.decode("""{"fast":123}""").isEmpty())
    }

    @Test
    fun `install and forLevel expose cache without disk access`() {
        PromptLevelRules.install(PromptLevelRules.encode(mapOf("standard" to "标准段")))
        try {
            assertEquals("标准段", PromptLevelRules.forLevel("standard"))
            assertNull(PromptLevelRules.forLevel("fast"))
            assertNull(PromptLevelRules.forLevel(null))
            assertNull(PromptLevelRules.forLevel(""))
        } finally {
            PromptLevelRules.clear()
        }
        assertNull(PromptLevelRules.forLevel("standard"))
    }
}
