package com.mobileagent.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolMarkupSanitizerTest {

    // ==================== 2026-11-08 真机：XML 工具调用写成正文 ====================

    /**
     * 精确复现 DB 证据（conversation 19 / message 211，release 0.1.150）：
     * `<system>执行写文件已关闭。</system>` + `<run_shell>{JSON}</run_shell>`。
     * 修复前该正文原样落库 → 用户看到标记、该轮空跑；修复后必须清成空。
     */
    @Test
    fun stripsExactConv19XmlToolCallBody() {
        val raw = """
            <system>执行写文件已关闭。</system>
            <run_shell>
            {"env": "linux", "command": "mkdir -p /sdcard/Download/kai-test"}
            </run_shell>
        """.trimIndent()
        val cleaned = ToolMarkupSanitizer.strip(raw)
        assertEquals("", cleaned)
        assertFalse(cleaned.contains("run_shell"))
        assertFalse(cleaned.contains("system"))
        assertFalse(cleaned.contains("mkdir"))
        assertFalse(cleaned.contains("{"))
    }

    /** 同一泄漏形态前后有正常正文时：只删标记，正文保留（且最多一个空行）。 */
    @Test
    fun stripsConv19BodyButKeepsSurroundingAnswer() {
        val raw = """
            已完成写文件步骤。
            <system>执行写文件已关闭。</system>
            <run_shell>
            {"env": "linux", "command": "mkdir -p /sdcard/x"}
            </run_shell>
            如需继续请直接回复。
        """.trimIndent()
        assertEquals(
            "已完成写文件步骤。\n\n如需继续请直接回复。",
            ToolMarkupSanitizer.strip(raw),
        )
    }

    /** 混合样例：正常文字 + 一个 XML 工具块 + 另一个正常 HTML 代码块 → 只删工具块。 */
    @Test
    fun stripsOnlyToolBlockAmongNormalTextAndHtml() {
        val raw = """
            布局已经改好。
            <run_shell>
            {"env": "linux", "command": "ls -la"}
            </run_shell>
            对照的 HTML 代码：
            ```html
            <div class="row"><span>KAI</span></div>
            ```
        """.trimIndent()
        val cleaned = ToolMarkupSanitizer.strip(raw)
        assertTrue(cleaned.startsWith("布局已经改好。"))
        assertTrue(cleaned.contains("对照的 HTML 代码："))
        assertTrue(cleaned.contains("<div class=\"row\"><span>KAI</span></div>"))
        assertTrue(cleaned.contains("```html"))
        assertFalse(cleaned.contains("run_shell"))
        assertFalse(cleaned.contains("ls -la"))
    }

    /** 孤儿未闭合工具标签 + JSON → 全删（不留 JSON 残渣）。 */
    @Test
    fun stripsOrphanUnclosedToolTagWithJsonToEnd() {
        val raw = """
            开始执行。
            <run_shell>
            {"env": "linux", "command": "mkdir -p /sdcard/x"}
        """.trimIndent()
        assertEquals("开始执行。", ToolMarkupSanitizer.strip(raw))
    }

    /** 弱模型常见写法：未闭合的 `<invoke name="…">` + JSON 也要清掉。 */
    @Test
    fun stripsOrphanInvokeWrapperWithJsonToEnd() {
        val raw = """
            接下来调用工具：
            <invoke name="run_shell">
            {"command": "ls"}
        """.trimIndent()
        assertEquals("接下来调用工具：", ToolMarkupSanitizer.strip(raw))
    }

    /** 弱模型常见格式：`<function_calls>` / `<tool_call>` / `<invoke>` 成对块。 */
    @Test
    fun stripsWeakModelWrapperBlocks() {
        val functionCalls = """
            <function_calls>
            <invoke name="run_shell">
            <parameter name="command">ls</parameter>
            </invoke>
            </function_calls>
        """.trimIndent()
        assertEquals("", ToolMarkupSanitizer.strip(functionCalls))

        val toolCall = """
            <tool_call>
            {"name": "run_shell", "arguments": {"command": "ls"}}
            </tool_call>
        """.trimIndent()
        assertEquals("", ToolMarkupSanitizer.strip(toolCall))

        val invoke = """
            <invoke name="read_file">
            {"path": "/sdcard/a.txt"}
            </invoke>
        """.trimIndent()
        assertEquals("", ToolMarkupSanitizer.strip(invoke))
    }

    /** 只漏了单独的开口/闭口标签时也要清掉，别让用户看到裸标签。 */
    @Test
    fun stripsLooseLeftoverToolTags() {
        val raw = "结果如下：</run_shell> 完成 <system>"
        assertEquals("结果如下： 完成", ToolMarkupSanitizer.strip(raw))
    }

    /**
     * 大量未闭合白名单标签不能卡死：成对块正则只在"存在白名单闭合标签"时才跑，
     * 否则 `<plan>` 这种重复开口标签会让非贪婪跨行匹配退化成 O(n²)（实测 3 万个 ≈20s）。
     */
    @Test
    fun handlesManyUnclosedWhitelistTagsQuickly() {
        val raw = "<plan> ".repeat(2_000) + "结束"
        assertEquals("结束", ToolMarkupSanitizer.strip(raw))
    }

    // ==================== 2026-11-05 旧样例：DSML（回归，保持原行为） ====================

    @Test
    fun stripsRawDsmlToolCallFromFinalText() {
        val raw = """
            完成，文件在 /sdcard/index.html。
            <||DSML|| calls>
            <||DSML|| invoke name="browser_click">
            <||DSML|| parameter name="ref" string="false">18</||DSML|| parameter>
            </||DSML|| invoke>
            </||DSML|| calls>
        """.trimIndent()
        val cleaned = ToolMarkupSanitizer.strip(raw)
        assertTrue(cleaned.startsWith("完成，文件在"))
        assertFalse(cleaned.contains("DSML"))
        assertFalse(cleaned.contains("browser_click"))
    }

    // ==================== 负例：普通 HTML/XML 绝不能被误删 ====================

    @Test
    fun keepsNormalTextAndOtherMarkup() {
        val raw = "正常代码：<div>hello</div>"
        assertEquals(raw, ToolMarkupSanitizer.strip(raw))
    }

    @Test
    fun keepsNormalHtmlAndXmlUntouched() {
        val raw = """
            <div class="box">hello</div>
            <LinearLayout android:layout_width="match_parent"></LinearLayout>
            <resources>
                <string name="app_name">KAI</string>
            </resources>
        """.trimIndent()
        assertEquals(raw, ToolMarkupSanitizer.strip(raw))
    }

    /** 只是"前缀相同"的普通标签（如 `<system-reminder>`、`<planning>`）不能当成白名单标签删。 */
    @Test
    fun doesNotStripTagsThatOnlyShareWhitelistPrefix() {
        val raw = "提示：<system-reminder>稍后再试</system-reminder>，计划 <planning>草稿</planning> 已保存。"
        assertEquals(raw, ToolMarkupSanitizer.strip(raw))
    }

    // ==================== 收尾：空串 / 空白 / 空行合并 ====================

    @Test
    fun blankInputsReturnEmpty() {
        assertEquals("", ToolMarkupSanitizer.strip(""))
        assertEquals("", ToolMarkupSanitizer.strip("   \n\n  "))
    }

    @Test
    fun collapsesExtraBlankLines() {
        val raw = "第一段\n\n\n\n第二段\n\n<run_shell>\n{}</run_shell>\n\n\n"
        assertEquals("第一段\n\n第二段", ToolMarkupSanitizer.strip(raw))
    }
}
