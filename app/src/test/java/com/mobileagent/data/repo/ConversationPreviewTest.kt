
package com.mobileagent.data.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话列表预览：压缩空白、过长截断。
 *
 * 2026-11-17 行为变更：tool/error 消息不再进预览（旧版显示 "🔧 " + 工具结果原文）。
 * 工具结果是写给模型的指令体（"用户拒绝执行该命令…不要重试同一命令"），
 * 原样亮在会话列表既吓人又泄内部话术；列表改取"最后一条用户/助手消息"（SQL 已过滤，
 * 这里返回空做第二道防御）。断言语义随行为变更同步改写（DEVLOG 2026-11-17 记录）。
 */
class ConversationPreviewTest {

    @Test
    fun userMessageKeptAsIs() {
        assertEquals("帮我整理下载目录", conversationPreview("user", "帮我整理下载目录"))
    }

    @Test
    fun toolMessageHiddenFromPreview() {
        // 工具结果是给模型的指令体，不当预览（2026-11-17 体验修复）
        assertEquals("", conversationPreview("tool", "用户拒绝执行该命令（原因：递归删除）。不要重试同一命令…"))
    }

    @Test
    fun errorMessageHiddenFromPreview() {
        assertEquals("", conversationPreview("error", "单步模型请求超时"))
    }

    @Test
    fun noticeMessageHiddenFromPreview() {
        assertEquals("", conversationPreview("notice", "本轮执行模式：开发"))
    }

    @Test
    fun whitespaceCollapsed() {
        assertEquals("第一行 第二行", conversationPreview("assistant", "第一行\n\n  第二行"))
    }

    @Test
    fun longPreviewTruncated() {
        val text = conversationPreview("assistant", "x".repeat(200), maxChars = 60)
        assertEquals(61, text.length)
        assertTrue(text.endsWith("…"))
    }

    @Test
    fun blankContentGivesEmptyPreview() {
        assertEquals("", conversationPreview("assistant", "   \n "))
    }
}
