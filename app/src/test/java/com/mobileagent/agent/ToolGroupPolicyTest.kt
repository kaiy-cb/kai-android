package com.mobileagent.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** P0 单步固定开销：按任务信号裁剪自动启用的工具组。 */
class ToolGroupPolicyTest {

    private val developGroups = setOf("code", "build", "browser", "verify", "misc")
    private val reverseGroups = setOf("reverse", "code", "build", "verify", "misc")

    @Test
    fun `simple file task keeps only verify group`() {
        val g = ToolGroupPolicy.groupsFor(developGroups, "Read /nonexistent/kai-test.txt", hasWorkspace = false)
        assertTrue("verify" in g)
        assertFalse("build" in g)
        assertFalse("code" in g)
        assertFalse("browser" in g)
        assertFalse("misc" in g)
    }

    @Test
    fun `build signals enable build group`() {
        val g = ToolGroupPolicy.groupsFor(developGroups, "用 gradle 构建 Android 项目并安装 apk", false)
        assertTrue("build" in g)
        assertTrue("verify" in g)
    }

    @Test
    fun `workspace enables code group`() {
        val g = ToolGroupPolicy.groupsFor(developGroups, "改一下这个文件", hasWorkspace = true)
        assertTrue("code" in g)
        assertTrue("build" in g)
    }

    @Test
    fun `reverse signals enable reverse group`() {
        val g = ToolGroupPolicy.groupsFor(reverseGroups, "用 frida hook 这个 APK 的登录方法", false)
        assertTrue("reverse" in g)
    }

    @Test
    fun `web signals enable browser and misc groups`() {
        val g = ToolGroupPolicy.groupsFor(developGroups, "做一个 HTML 网页并用浏览器预览", false)
        assertTrue("browser" in g)
        assertTrue("misc" in g)
    }

    @Test
    fun `daily empty groups stay empty`() {
        assertTrue(ToolGroupPolicy.groupsFor(emptySet(), "任意任务", true).isEmpty())
    }

    @Test
    fun `app development phrasing enables build group`() {
        // 2026-11-10 真机：用户说「帮我开发一个APP」时 build 组首轮没自动开，
        // 模型只看到本机 android_build，先走本地 setup。软件类任务必须首轮带 build 组（含云端工具）。
        val g = ToolGroupPolicy.groupsFor(developGroups, "帮我开发一个APP", hasWorkspace = false)
        assertTrue("build" in g)
    }

    @Test
    fun `agent loop wires group policy`() {
        val src = listOf(
            File("src/main/java/com/mobileagent/agent/AgentLoop.kt"),
            File("app/src/main/java/com/mobileagent/agent/AgentLoop.kt"),
        ).firstOrNull { it.isFile }?.readText() ?: error("找不到 AgentLoop.kt")
        assertTrue(src.contains("ToolGroupPolicy.groupsFor("))
        assertTrue(src.contains("userText = userText,"))
    }
}
