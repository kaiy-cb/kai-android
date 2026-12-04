package com.mobileagent.ui.chat

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-11-16 用户两条要求：
 * 1) 界面里不许再出现「本轮执行模式：自动 → X」这类档位提示（无档位化）；
 * 2) 会员引导按 A 方案：只在云端能力被会员门禁拦下时出现、可关闭、跳会员页。
 */
class ChatUpsellAndNoLevelNoticeTest {

    private fun read(path: String) = File(path).readText()

    @Test
    fun `no agent level notice anywhere in ui or agent loop`() {
        val loop = read("src/main/java/com/mobileagent/agent/AgentLoop.kt")
        assertFalse("AgentLoop 不应再落档位提示", loop.contains("本轮执行模式"))
        val screen = read("src/main/java/com/mobileagent/ui/chat/ChatScreen.kt")
        assertFalse("聊天页不应再出现档位提示", screen.contains("本轮执行模式"))
    }

    @Test
    fun `cloud upsell card exists and is dismissible`() {
        val screen = read("src/main/java/com/mobileagent/ui/chat/ChatScreen.kt")
        assertTrue("应渲染会员引导卡", screen.contains("CloudUpsellCard("))
        assertTrue("只在会员门禁命中时出现", screen.contains("云端环境是会员功能"))
        assertTrue("可关闭", screen.contains("cloudUpsellDismissed"))
        assertTrue("关闭按钮", screen.contains("以后再说"))
        assertTrue("跳会员页", screen.contains("onOpenMembership()"))
        assertTrue("说明不影响本机任务", screen.contains("本机任务不受影响"))
    }
}
