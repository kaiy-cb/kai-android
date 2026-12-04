package com.mobileagent.tools

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ask_user 参数清洗：真机（0.1.10）出现过模型把选项写成 DSML 标记塞进 question，
 * 客户端原样展示成一串原始标记、且没有可点选项。
 */
class AskUserSanitizerTest {

    /** 真机原始样本（全角竖线 U+FF5C），来自 conv5 的 ask_user 参数。 */
    private val realSample = """
        外挂交付形态选哪种？（功能默认做：无敌、无限子弹）

        选项说明：
        · root 注入版：不改 APK。
        · 改装 APK：要卸载原版。

        <｜｜DSML｜｜ calls>
        <｜｜DSML｜｜ invoke name="options" string="false">[{"label": "root 注入版（推荐，不丢存档）", "description": "独立 so + 注入器"}, {"label": "改装 APK（内置菜单）", "description": "重新打包签名"}]
    """.trimIndent()

    @Test
    fun `extracts options embedded with full-width dsml markers`() {
        val r = AskUserSanitizer.sanitize(realSample, emptyList())
        assertEquals(2, r.options.size)
        assertEquals("root 注入版（推荐，不丢存档）", r.options[0].label)
        assertEquals("独立 so + 注入器", r.options[0].description)
        assertEquals("改装 APK（内置菜单）", r.options[1].label)
        assertFalse("不能把原始标记展示给用户：" + r.question, r.question.contains("DSML"))
        assertFalse("不能把原始标记展示给用户：" + r.question, r.question.contains("invoke"))
        assertTrue(r.question.startsWith("外挂交付形态选哪种？"))
        assertTrue(r.question.endsWith("要卸载原版。"))
    }

    @Test
    fun `supports ascii double pipe and extra attributes`() {
        val q = """
            选哪个？
            <||DSML|| calls>
            <||DSML|| invoke name="options" string="false">[{"label": "A"}, {"label": "B", "description": "b 说明"}]
        """.trimIndent()
        val r = AskUserSanitizer.sanitize(q, emptyList())
        assertEquals(listOf("A", "B"), r.options.map { it.label })
        assertEquals("b 说明", r.options[1].description)
        assertEquals("选哪个？", r.question)
    }

    @Test
    fun `explicit options win over recovered ones`() {
        val explicit = listOf(QuestionGate.Option("甲", "a"), QuestionGate.Option("乙", "b"))
        val r = AskUserSanitizer.sanitize(realSample, explicit)
        assertEquals(explicit, r.options)
        assertFalse(r.question.contains("DSML"))
    }

    @Test
    fun `leaves a normal question untouched`() {
        val r = AskUserSanitizer.sanitize("正常问题？", emptyList())
        assertEquals("正常问题？", r.question)
        assertTrue(r.options.isEmpty())
    }

    @Test
    fun `strips model replacement chars from question and options`() {
        // 2026-11-01 真机：模型偶发输出损坏 UTF-8（U+FFFD），例如“无广\uFFFD\uFFFD无权限”。
        val r = AskUserSanitizer.sanitize(
            "想给你开发哪一类 App？（纯本地、离线可用、无广\uFFFD\uFFFD无权限）",
            listOf(QuestionGate.Option("记账\uFFFD本", "记\uFFFD支")),
        )
        assertEquals("想给你开发哪一类 App？（纯本地、离线可用、无广无权限）", r.question)
        assertEquals("记账本", r.options[0].label)
        assertEquals("记支", r.options[0].description)
    }

    @Test
    fun `strips markers even when payload is malformed`() {
        val q = """
            正文
            <｜｜DSML｜｜ invoke name="options" string="false">[{"label": "坏掉
        """.trimIndent()
        val r = AskUserSanitizer.sanitize(q, emptyList())
        assertEquals("正文", r.question)
        assertTrue(r.options.isEmpty())
    }

    /**
     * 2026-11-01 审计 P1：上一轮只给旧单问题路径接了清洗，`questions` 数组路径未清洗
     * → 多问题时用户仍会看到 U+FFFD 坏字符。这里锁住数组路径的清洗/空项过滤/去重。
     */
    @Test
    fun `questions array fields are sanitized`() {
        val arr = buildJsonArray {
            add(
                buildJsonObject {
                    put("title", "想开发哪类 App？（纯本地、无广\uFFFD\uFFFD无权限）")
                    put("multiple", false)
                    put("default", "记账\uFFFD本")
                    putJsonArray("options") {
                        add(buildJsonObject { put("label", "记账\uFFFD本"); put("description", "纯本地\uFFFD") })
                        add(buildJsonObject { put("label", "\uFFFD\uFFFD") }) // 清洗后为空 → 丢弃
                        add(buildJsonObject { put("label", "记账本"); put("description", "重复项") }) // 重名 → 去重
                    }
                },
            )
        }
        val qs = AskUserSanitizer.parseQuestions(arr)
        assertEquals(1, qs.size)
        assertEquals("想开发哪类 App？（纯本地、无广无权限）", qs[0].title)
        assertEquals(listOf("记账本"), qs[0].options.map { it.label })
        assertEquals("纯本地", qs[0].options[0].description)
        assertEquals("记账本", qs[0].defaultLabel)
    }

    @Test
    fun `parseQuestions drops blank titles and strips dsml`() {
        val arr = buildJsonArray {
            add(buildJsonObject { put("title", "   ") }) // 空标题 → 丢弃
            add(
                buildJsonObject {
                    put(
                        "title",
                        "继续吗？ <｜｜DSML｜｜ invoke name=\"options\" string=\"false\">[{\"label\":\"x\"}]",
                    )
                    putJsonArray("options") { add(buildJsonObject { put("label", "继续") }) }
                },
            )
        }
        val qs = AskUserSanitizer.parseQuestions(arr)
        assertEquals(1, qs.size)
        assertFalse("不能把原始标记展示给用户：" + qs[0].title, qs[0].title.contains("DSML"))
        assertTrue(qs[0].title.startsWith("继续吗？"))
    }

    @Test
    fun `explicit options are cleaned deduped and blanks removed`() {
        val r = AskUserSanitizer.sanitize(
            "选一个",
            listOf(
                QuestionGate.Option("甲\uFFFD", ""),
                QuestionGate.Option("乙", ""),
                QuestionGate.Option("甲", "重复"),
            ),
        )
        // 清洗后重名只留一个；正常选项不能误删
        assertEquals(listOf("甲", "乙"), r.options.map { it.label })
    }
}
