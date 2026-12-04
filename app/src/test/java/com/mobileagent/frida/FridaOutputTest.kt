package com.mobileagent.frida

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Frida 结构化事件抽取（hooks.jsonl / 报告统计的地基）。 */
class FridaOutputTest {

    @Test
    fun `extracts only prefixed valid json events`() {
        val output = """
            [java] hooked 2 overload(s)
            [KAI] {"tpl":"java-hook","event":"return","data":{"ret":"ok"}}
            normal log line
            [KAI] not-json
            [KAI] {"tpl":"crypto-trace","event":"cipher","data":{"alg":"AES"}}
        """.trimIndent()
        val events = FridaOutput.extract(output)
        assertEquals(2, events.size)
        assertTrue(events[0].contains("java-hook"))
        assertTrue(events[1].contains("crypto-trace"))
    }

    @Test
    fun `summary counts by template`() {
        val events = listOf(
            """{"tpl":"java-hook","event":"return"}""",
            """{"tpl":"java-hook","event":"return"}""",
            """{"tpl":"ssl-pinning-bypass","event":"pinner_bypass"}""",
        )
        val summary = FridaOutput.summary(events)
        assertTrue(summary.contains("3 条"))
        assertTrue(summary.contains("java-hook×2"))
    }

    /**
     * 回归：self_test 的样例必须是**真实换行**的普通字符串。
     * 2026-10-31 真机自检恒 FAIL 的根因就是写成了 raw string（\n 是字面量、[KAI] 不在行首）。
     */
    @Test
    fun `self_test sample is a real newline and parses`() {
        assertEquals(1, FridaOutput.extract(FridaOutput.SELF_TEST_SAMPLE).size)
        assertTrue(FridaOutput.extract(FridaOutput.SELF_TEST_SAMPLE)[0].contains("\"tpl\":\"self\""))
        // 对照：字面量 \n（raw string 的写法）不应被当成换行 → 0 条（解释旧 bug，防止再写回去）
        assertEquals(0, FridaOutput.extract("""[java] log\n[KAI] {"tpl":"self","event":"ok"}""").size)
    }

    @Test
    fun `empty output is reported honestly`() {
        assertEquals("结构化事件：0 条（模板里用 kai() 输出才会被统计）", FridaOutput.summary(FridaOutput.extract("plain logs only")))
        assertEquals("", FridaOutput.toJsonl(emptyList()))
    }
}
