package com.mobileagent.agent

import com.mobileagent.guides.CaseTemplate
import com.mobileagent.guides.DomainHint
import com.mobileagent.guides.GuidePackPayload
import com.mobileagent.guides.GuidePackRuntime
import com.mobileagent.guides.Playbook
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 领域路由（防拆包版）：关键词仍在本地（纯检测逻辑），**提示长文本来自云端 Guide Pack**；
 * 云端文案未加载时不注入任何提示（返回 null），绝不臆造流程。
 */
class DomainRouterTest {

    @After
    fun tearDown() {
        GuidePackRuntime.install(null)
    }

    private fun installHints() {
        GuidePackRuntime.install(
            GuidePackPayload(
                playbooks = listOf(Playbook(id = "reverse-apk", title = "t", steps = listOf("s"))),
                caseTemplate = CaseTemplate(summaryHeading = "## 摘要"),
                domainHints = listOf(
                    DomainHint("逆向/游戏安全", "REVERSE-HINT"),
                    DomainHint("渗透/安全", "PENTEST-HINT"),
                    DomainHint("游戏开发", "GAMEDEV-HINT"),
                    DomainHint("前端", "FRONTEND-HINT"),
                    DomainHint("后端", "BACKEND-HINT"),
                    DomainHint("Android 开发", "ANDROID-HINT"),
                ),
                toolHints = mapOf("playbook" to mapOf("header" to "## {title}")),
            ),
            packVersion = 3,
        )
    }

    @Test
    fun `reverse and game security route`() {
        installHints()
        val hint = DomainRouter.hintFor("帮我分析这个 APK 的加固和外挂检测，再用 Frida hook 一下")
        assertEquals("逆向/游戏安全", hint?.label)
        assertEquals("REVERSE-HINT", hint?.text)
    }

    @Test
    fun `pentest route`() {
        installHints()
        val hint = DomainRouter.hintFor("对这个 API 做一次渗透测试，看看有没有越权和 SQL 注入")
        assertEquals("渗透/安全", hint?.label)
        assertEquals("PENTEST-HINT", hint?.text)
    }

    @Test
    fun `game dev frontend backend and android route`() {
        installHints()
        assertEquals("游戏开发", DomainRouter.hintFor("帮我写一个 Unity 的背包系统，顺便调一下 shader")?.label)
        assertEquals("前端", DomainRouter.hintFor("把这个 React 页面布局和样式改一下")?.label)
        assertEquals("后端", DomainRouter.hintFor("后端接口的数据库和鉴权要重构")?.label)
        assertEquals("Android 开发", DomainRouter.hintFor("用 Kotlin 和 Gradle 调一下这个 Android 工程的构建")?.label)
    }

    @Test
    fun `hint text comes from the cloud pack and is null when not loaded`() {
        // 未加载：即使能判出领域，也不能注入任何本地提示
        assertNull(DomainRouter.hintFor("帮我分析这个 APK 的加固"))
        installHints()
        assertTrue(DomainRouter.hintFor("帮我分析这个 APK 的加固")?.text == "REVERSE-HINT")
        // 包里有领域但缺该 label 时：返回 null（不注入）
        GuidePackRuntime.install(
            GuidePackPayload(domainHints = listOf(DomainHint("前端", "X"))),
            packVersion = 4,
        )
        assertNull(DomainRouter.hintFor("帮我分析这个 APK 的加固"))
        assertEquals("X", DomainRouter.hintFor("React 页面改一下")?.text)
    }

    @Test
    fun `generic task no hint and keyword routing stays local`() {
        installHints()
        assertNull(DomainRouter.hintFor("帮我查一下今天的天气"))
        assertNull(DomainRouter.hintFor("你好"))
        // 纯路由（不依赖云端）也能判 label
        assertEquals(DomainRouter.LABEL_REVERSE, DomainRouter.labelFor("frida hook apk"))
        assertNull(DomainRouter.labelFor("今天天气不错"))
    }
}
