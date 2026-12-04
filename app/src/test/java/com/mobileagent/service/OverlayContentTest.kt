package com.mobileagent.service

import com.mobileagent.agent.TodoItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 执行浮层文案回归：把话说明白——当前在干什么 + 计划视角的"正在做/下一步"。
 */
class OverlayContentTest {

    private fun item(text: String, status: String) = TodoItem(text, status)

    @Test
    fun `title carries status elapsed and single task`() {
        val c = OverlayContent.build("正在执行 tap：微信", emptyList(), 12, 1)
        assertEquals("正在执行 tap：微信 · 12s", c.title)
        assertNull(c.plan)
    }

    @Test
    fun `multiple tasks are noted`() {
        val c = OverlayContent.build("正在执行 run_shell：ls", emptyList(), 5, 3)
        assertTrue(c.title.endsWith("· 共 3 个任务"))
    }

    @Test
    fun `blank status falls back`() {
        val c = OverlayContent.build("   ", emptyList(), 0, 1)
        assertEquals("正在执行… · 0s", c.title)
    }

    @Test
    fun `plan shows in-progress item with progress counts`() {
        val todos = listOf(
            item("读配置文件", "done"),
            item("修改参数", "in_progress"),
            item("重启验证", "pending"),
        )
        val c = OverlayContent.build("正在执行 edit_file", todos, 30, 1)
        assertEquals("正在做：修改参数（1/3）", c.plan)
    }

    @Test
    fun `plan falls back to next pending when nothing in progress`() {
        val todos = listOf(item("第一步", "done"), item("第二步", "pending"))
        val c = OverlayContent.build("正在思考…", todos, 3, 1)
        assertEquals("下一步：第二步（1/2）", c.plan)
    }

    @Test
    fun `all done means no plan line`() {
        val todos = listOf(item("a", "done"), item("b", "done"))
        val c = OverlayContent.build("正在收尾", todos, 9, 1)
        assertNull(c.plan)
    }

    @Test
    fun `elapsed seconds are carried for the collapsed pill`() {
        val c = OverlayContent.build("正在执行 cloud_run", emptyList(), 302, 1)
        assertEquals(302L, c.elapsedSec)
    }

    @Test
    fun `compact title drops elapsed tail`() {
        assertEquals(
            "正在执行 cloud_run",
            OverlayContent.compactTitle("正在执行 cloud_run · 302s"),
        )
    }

    @Test
    fun `compact title drops tool arguments too`() {
        assertEquals(
            "正在执行 run_shell",
            OverlayContent.compactTitle("正在执行 run_shell: date +%T; sleep 240 · 101s"),
        )
        assertEquals(
            "正在执行 tap",
            OverlayContent.compactTitle("正在执行 tap：微信 · 12s"),
        )
    }

    @Test
    fun `compact title keeps pending confirmation text`() {
        assertEquals(
            "需要你确认：是否允许删除",
            OverlayContent.compactTitle("需要你确认：是否允许删除"),
        )
    }

    @Test
    fun `compact title truncates long text`() {
        val out = OverlayContent.compactTitle("正在反汇编定位关键逻辑并核对所有调用链", maxChars = 10)
        assertEquals("正在反汇编定位关键…", out)
    }

    @Test
    fun `compact title keeps text without tail intact`() {
        assertEquals("正在思考…", OverlayContent.compactTitle("正在思考…"))
    }

    @Test
    fun `progress fraction handles empty and partial lists`() {
        assertEquals(0f, OverlayContent.progressFraction(0, 0), 0.0001f)
        assertEquals(0.5f, OverlayContent.progressFraction(2, 4), 0.0001f)
        assertEquals(1f, OverlayContent.progressFraction(9, 4), 0.0001f)
    }
}
