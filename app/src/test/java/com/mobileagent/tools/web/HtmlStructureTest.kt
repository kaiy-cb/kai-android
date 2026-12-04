package com.mobileagent.tools.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Web 结构 diff：DOM 节点归一化 + 新增/消失识别（像素 diff 的补充）。 */
class HtmlStructureTest {

    private val before = """
        <html><body>
          <div id="app" class="root container">
            <h1 class="title">你好</h1>
            <button class="btn primary" aria-label="提交">提交</button>
          </div>
          <script>console.log('ignored')</script>
        </body></html>
    """.trimIndent()

    private val after = """
        <html><body>
          <div id="app" class="root container">
            <h1 class="title">你好</h1>
            <button class="btn danger" aria-label="删除">删除</button>
            <span class="hint">新提示</span>
          </div>
        </body></html>
    """.trimIndent()

    @Test
    fun `extracts normalized nodes and skips script`() {
        val nodes = HtmlStructure.nodes(before)
        assertTrue(nodes.contains("div#app.root.container"))
        assertTrue(nodes.contains("h1.title"))
        assertTrue(nodes.contains("button.btn.primary[提交]"))
        assertTrue(nodes.none { it.startsWith("script") })
    }

    @Test
    fun `diff reports added and removed nodes`() {
        val diff = HtmlStructure.diff(HtmlStructure.nodes(before), HtmlStructure.nodes(after))
        assertTrue(diff.added.any { it.contains("span.hint") })
        assertTrue(diff.added.any { it.contains("button.btn.danger") })
        assertTrue(diff.removed.any { it.contains("button.btn.primary") })
        assertTrue(diff.describe().contains("新增"))
    }

    @Test
    fun `identical structure has no changes`() {
        val nodes = HtmlStructure.nodes(before)
        val diff = HtmlStructure.diff(nodes, nodes)
        assertEquals(0, diff.added.size)
        assertEquals(0, diff.removed.size)
        assertEquals(nodes.size, diff.sameCount)
    }
}
