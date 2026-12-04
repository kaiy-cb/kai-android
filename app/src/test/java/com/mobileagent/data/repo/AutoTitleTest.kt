package com.mobileagent.data.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 自动会话标题：压缩空白 + 超长时截断并显式加省略号（别再硬切半截路径）。 */
class AutoTitleTest {

    @Test
    fun shortTextKeptAsIs() {
        assertEquals("列出下载目录", ConversationRepository.buildAutoTitle("列出下载目录"))
    }

    @Test
    fun whitespaceCollapsedAndTrimmed() {
        assertEquals("a b c", ConversationRepository.buildAutoTitle("  a\n b\t c  "))
    }

    @Test
    fun longTextTruncatedWithEllipsis() {
        val title = ConversationRepository.buildAutoTitle("list files in /sdcard/Download")
        assertEquals(19, title.length) // 18 个字符 + 省略号
        assertTrue(title.endsWith("…"))
        assertTrue(title.startsWith("list files in"))
    }

    @Test
    fun blankStaysBlank() {
        assertEquals("", ConversationRepository.buildAutoTitle("   \n\t "))
    }
}
