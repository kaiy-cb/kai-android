package com.mobileagent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 工具按域裁剪的纯逻辑测试：锁住「黑名单式 + 基础工具永不藏 + 主航道不裁」。
 *
 * 设计目标：让弱模型每轮少背几千 token 的专用工具说明书，同时**绝不因裁剪卡死任务**——
 * 被藏的工具仍可被显式调用，且 run_shell 永远是逃生舱。
 */
class ToolDomainsTest {

    @Test
    fun reverseDomainHidesNothing() {
        // 逆向/安全是产品主航道：全套工具照旧，一个字都不藏
        assertEquals(emptySet<String>(), ToolDomains.hiddenFor("分析这个 apk 的加固方式并脱壳"))
        assertEquals(emptySet<String>(), ToolDomains.hiddenFor("做一次渗透测试，先扫描端口和攻击面"))
    }

    @Test
    fun codingDomainHidesOnlyReverseGroup() {
        val hidden = ToolDomains.hiddenFor("给这个后端项目加一个用户鉴权接口")
        // 逆向专用组被藏
        assertTrue("frida_run" in hidden)
        assertTrue("apk_info" in hidden)
        assertTrue("case_start" in hidden)
        assertTrue("linux_toolchain" in hidden)
        // 开发任务保留终端与构建
        assertFalse("terminal_open" in hidden)
        assertFalse("android_build" in hidden)
        // 基础工具永不隐藏
        assertFalse("run_shell" in hidden)
        assertFalse("read_file" in hidden)
        assertFalse("todo_write" in hidden)
        assertFalse("ask_user" in hidden)
    }

    @Test
    fun generalTaskHidesReverseAndTerminal() {
        val hidden = ToolDomains.hiddenFor("帮我分析个东西")
        assertTrue("frida_run" in hidden)
        assertTrue("terminal_open" in hidden)
        // 短句开发任务常落在通用域（如「帮我开发个APP」没领域关键词），构建不能藏
        assertFalse("android_build" in hidden)
        // 通用任务保留网页检索与界面能力
        assertFalse("web_search" in hidden)
        assertFalse("tap" in hidden)
    }

    @Test
    fun uiTaskHidesBuildWrapperOnly() {
        val hidden = ToolDomains.hiddenFor("打开微信给某人发消息")
        assertTrue("android_build" in hidden)
        assertTrue("frida_run" in hidden)
        // 界面工具当然保留
        assertFalse("tap" in hidden)
        assertFalse("dump_screen" in hidden)
        assertFalse("screenshot" in hidden)
    }

    @Test
    fun blankInputNoTrim() {
        assertTrue(ToolDomains.hiddenFor("").isEmpty())
        assertTrue(ToolDomains.hiddenFor("   ").isEmpty())
    }

    @Test
    fun unknownToolsStayVisibleByDefault() {
        // 黑名单式：不在任何隐藏组里的名字（含未来新增工具）默认可见——绝不会被误藏
        val hidden = ToolDomains.hiddenFor("帮我开发个游戏APP")
        assertFalse("future_tool" in hidden)
        assertFalse("android_build" in hidden)
    }

    @Test
    fun uiDetectionDoesNotStealCodingDomain() {
        // 领域优先级：开发关键词优先于界面关键词，避免「打开 Android Studio 跑一下」被误判成界面任务
        val hidden = ToolDomains.hiddenFor("打开 Android Studio 跑一下这个工程")
        assertFalse("开发任务不该藏构建", "android_build" in hidden)
    }
}
