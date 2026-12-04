package com.mobileagent.perception

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * root 通道的读屏解析：uiautomator 的 XML 必须能还原成与无障碍通道**同格式**的元素列表，
 * 这样模型看到的 element_id 语义在两条通道下完全一致。
 */
class UiautomatorXmlTest {

    private val xml = """<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
<hierarchy rotation="0">
  <node index="0" text="" resource-id="" class="android.widget.FrameLayout" package="com.example.app" content-desc="" checkable="false" checked="false" clickable="false" enabled="true" focusable="false" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[0,0][1080,2400]">
    <node index="0" text="发送" resource-id="com.example.app:id/send" class="android.widget.Button" package="com.example.app" content-desc="" checkable="false" checked="false" clickable="true" enabled="true" focusable="true" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[900,2100][1050,2200]" />
    <node index="1" text="" resource-id="com.example.app:id/input" class="android.widget.EditText" package="com.example.app" content-desc="输入框" checkable="false" checked="false" clickable="true" enabled="true" focusable="true" focused="true" scrollable="false" long-clickable="true" password="false" selected="false" bounds="[60,2100][880,2200]" />
    <node index="2" text="看不见的" resource-id="" class="android.widget.TextView" package="com.example.app" content-desc="" checkable="false" checked="false" clickable="false" enabled="true" focusable="false" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[0,0][0,0]" />
  </node>
</hierarchy>"""

    @Test
    fun parsesTreeAndAttributes() {
        val parsed = UiautomatorXml.parse(xml)
        assertNotNull(parsed)
        parsed!!
        assertEquals("com.example.app", parsed.packageName)
        assertEquals(0, parsed.rotation)
        assertEquals("android.widget.FrameLayout", parsed.root.className)
        assertEquals(3, parsed.root.children.size)

        val button = parsed.root.children[0]
        assertEquals("发送", button.text)
        assertTrue(button.clickable)
        assertEquals(listOf(900, 2100, 1050, 2200), button.bounds.toList())

        val input = parsed.root.children[1]
        assertTrue("EditText 必须被识别为可输入", input.editable)
        assertEquals("输入框", input.contentDescription)
        assertNull(input.text)

        // 不可见节点（bounds 全 0）不能被当成可点目标
        assertTrue(!parsed.root.children[2].visible)
    }

    @Test
    fun dumpsIntoTheSameFormatAsAccessibilityChannel() {
        val parsed = UiautomatorXml.parse(xml)!!
        val result = UiTreeDumper().dump(parsed.root, "App: 示例 (com.example.app)")
        // 容器节点（无文字、不可操作）被折叠；按钮与输入框各占一个编号
        assertEquals(2, result.elements.size)
        assertTrue(result.text.contains("[1] Button \"发送\" click @(975,2150)"))
        assertTrue(result.text.contains("[2] EditText"))
        assertTrue(result.text.contains("edit"))
        // payload 是坐标边界（root 通道按坐标点按），不是 AccessibilityNodeInfo
        val payload = result.elements[0].payload
        assertTrue(payload is IntArray)
        assertEquals(listOf(900, 2100, 1050, 2200), (payload as IntArray).toList())
    }

    @Test
    fun boundsAndEditableDetectionAreRobust() {
        assertEquals(listOf(1, 2, 3, 4), UiautomatorXml.parseBounds("[1,2][3,4]").toList())
        assertEquals(listOf(0, 0, 0, 0), UiautomatorXml.parseBounds("").toList())
        assertEquals(listOf(0, 0, 0, 0), UiautomatorXml.parseBounds("garbage").toList())
        assertTrue(UiautomatorXml.isEditableClass("android.widget.EditText"))
        assertTrue(UiautomatorXml.isEditableClass("androidx.appcompat.widget.AppCompatEditText"))
        assertTrue(UiautomatorXml.isEditableClass("android.widget.AutoCompleteTextView"))
        assertTrue(!UiautomatorXml.isEditableClass("android.widget.TextView"))
    }

    @Test
    fun brokenInputFailsInsteadOfCrashing() {
        assertNull(UiautomatorXml.parse(""))
        assertNull(UiautomatorXml.parse("<hierarchy rotation=\"0\"></hierarchy>"))
        assertNull(UiautomatorXml.parse("not xml at all"))
    }
}
