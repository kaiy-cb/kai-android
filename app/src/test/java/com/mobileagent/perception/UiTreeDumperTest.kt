package com.mobileagent.perception

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeNode(
    override val className: String = "android.widget.FrameLayout",
    override val text: String? = null,
    override val contentDescription: String? = null,
    override val viewId: String? = null,
    override val clickable: Boolean = false,
    override val longClickable: Boolean = false,
    override val editable: Boolean = false,
    override val scrollable: Boolean = false,
    override val checkable: Boolean = false,
    override val checked: Boolean = false,
    override val enabled: Boolean = true,
    override val visible: Boolean = true,
    override val bounds: IntArray = intArrayOf(0, 0, 100, 200),
    override val payload: Any? = null,
    override val children: List<DumpNode> = emptyList(),
) : DumpNode

class UiTreeDumperTest {

    @Test
    fun `numbers elements in document order and computes centers`() {
        val tree = FakeNode(
            className = "android.widget.LinearLayout",
            children = listOf(
                FakeNode(
                    className = "android.widget.Button",
                    text = "发送",
                    clickable = true,
                    bounds = intArrayOf(0, 0, 200, 100),
                ),
                FakeNode(
                    className = "android.widget.EditText",
                    text = "你好",
                    editable = true,
                    bounds = intArrayOf(0, 100, 400, 200),
                ),
            ),
        )
        val result = UiTreeDumper().dump(tree, "header")
        assertEquals(2, result.elements.size)
        assertEquals(1, result.elements[0].id)
        assertEquals("Button", result.elements[0].className)
        assertEquals(100, result.elements[0].cx)
        assertEquals(50, result.elements[0].cy)
        assertTrue(result.elements[0].flags.contains("click"))
        assertTrue(result.elements[1].flags.contains("edit"))
        assertTrue(result.text.contains("""[1] Button "发送" click @(100,50)"""))
    }

    @Test
    fun `dedupes text repeated from an ancestor container`() {
        val tree = FakeNode(
            className = "android.widget.FrameLayout",
            text = "设置",
            children = listOf(FakeNode(className = "android.widget.TextView", text = "设置")),
        )
        val result = UiTreeDumper().dump(tree, "h")
        assertEquals(1, result.elements.size)
    }

    @Test
    fun `keeps actionable nodes without text and shows view id`() {
        val tree = FakeNode(
            children = listOf(
                FakeNode(
                    className = "android.widget.ImageButton",
                    clickable = true,
                    viewId = "com.example:id/menu",
                ),
            ),
        )
        val result = UiTreeDumper().dump(tree, "h")
        assertEquals(1, result.elements.size)
        assertTrue(result.text.contains("id=menu"))
    }

    @Test
    fun `caps element count and marks truncation`() {
        val children = (1..300).map {
            FakeNode(className = "android.widget.Button", text = "按钮$it", clickable = true)
        }
        val tree = FakeNode(children = children)
        val result = UiTreeDumper(maxElements = 50).dump(tree, "h")
        assertEquals(50, result.elements.size)
        assertTrue(result.truncated)
        assertTrue(result.text.contains("已截断"))
    }

    @Test
    fun `respects character budget`() {
        val children = (1..100).map {
            FakeNode(
                className = "android.widget.Button",
                text = "很长的按钮名称".repeat(10) + it,
                clickable = true,
            )
        }
        val tree = FakeNode(children = children)
        val result = UiTreeDumper(maxElements = 200, maxChars = 600).dump(tree, "h")
        assertTrue(result.truncated)
        assertTrue(result.elements.size < 100)
        assertTrue(result.text.length < 1500)
    }

    @Test
    fun `prefers actionable elements when over cap`() {
        val children = (1..60).map {
            FakeNode(className = "android.widget.TextView", text = "说明文字$it")
        } + FakeNode(className = "android.widget.Button", text = "确定", clickable = true)
        val tree = FakeNode(children = children)
        val result = UiTreeDumper(maxElements = 5).dump(tree, "h")
        assertEquals(5, result.elements.size)
        assertTrue(result.elements.any { it.label == "确定" })
    }

    @Test
    fun `marks disabled and checked states`() {
        val tree = FakeNode(
            children = listOf(
                FakeNode(
                    className = "android.widget.CheckBox",
                    text = "同意",
                    checkable = true,
                    checked = true,
                    clickable = true,
                ),
                FakeNode(className = "android.widget.Button", text = "不可用", clickable = true, enabled = false),
            ),
        )
        val result = UiTreeDumper().dump(tree, "h")
        assertTrue(result.elements[0].flags.contains("checked"))
        assertTrue(result.elements[1].flags.contains("disabled"))
    }
}
