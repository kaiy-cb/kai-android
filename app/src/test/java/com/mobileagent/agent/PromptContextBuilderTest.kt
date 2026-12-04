package com.mobileagent.agent

import com.mobileagent.data.db.MessageRow
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptContextBuilderTest {

    private fun msg(role: String, content: String, id: Long = 1) = MessageRow(
        id = id,
        conversationId = 1,
        role = role,
        content = content,
        createdAt = id,
    )

    @Test
    fun `build includes title workspace recent messages and project summary`() {
        val context = PromptContextBuilder.build(
            title = "优化 KAI UI",
            workspace = "/data/project",
            messages = listOf(msg("user", "输入框排版不好看"), msg("assistant", "我来重排")),
            fileSummary = "根目录：app/, build.gradle.kts",
        )
        assertTrue(context!!.contains("会话：优化 KAI UI"))
        assertTrue(context.contains("工作区：/data/project"))
        assertTrue(context.contains("用户：输入框排版不好看"))
        assertTrue(context.contains("助手：我来重排"))
        assertTrue(context.contains("项目摘要"))
    }

    @Test
    fun `only last six messages are kept and content is truncated`() {
        val messages = (1..10).map { msg("user", "第${it}条".repeat(200), id = it.toLong()) }
        val kept = PromptContextBuilder.recentMessages(messages)
        assertEquals(6, kept.size)
        assertEquals("第5条", kept.first().content.take(3))
        val context = PromptContextBuilder.build("t", null, messages)!!
        assertTrue(context.length <= PromptContextBuilder.MAX_CONTEXT_CHARS)
        assertFalse(context.contains("第4条"))
    }

    @Test
    fun `tool and blank messages are ignored`() {
        val messages = listOf(
            msg("user", "真实问题"),
            msg("tool", "工具输出"),
            msg("assistant", "   "),
            msg("assistant", "回答"),
        )
        val kept = PromptContextBuilder.recentMessages(messages)
        assertEquals(listOf("真实问题", "回答"), kept.map { it.content })
    }

    @Test
    fun `empty conversations produce null context`() {
        assertNull(PromptContextBuilder.build(null, null, emptyList(), null))
        assertNull(PromptContextBuilder.build("  ", "", listOf(msg("tool", "x")), " "))
    }

    @Test
    fun `project summary lists root files and key config excerpts with a cap`() {
        val dir = File(System.getProperty("java.io.tmpdir"), "kai-ctx-" + System.nanoTime())
        assertTrue(dir.mkdirs())
        try {
            File(dir, "build.gradle.kts").writeText("plugins { id(\"com.android.application\") }\n" + "x".repeat(2000))
            File(dir, "README.md").writeText("# KAI\n一个手机 Agent 项目")
            File(dir, "app").mkdirs()
            val summary = PromptContextBuilder.summarizeWorkspace(dir)!!
            assertTrue(summary.contains("根目录"))
            assertTrue(summary.contains("build.gradle.kts"))
            assertTrue(summary.contains("com.android.application"))
            assertTrue(summary.contains("README.md"))
            assertTrue(summary.length <= 1200)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `missing workspace returns null`() {
        assertNull(PromptContextBuilder.summarizeWorkspace(File(System.getProperty("java.io.tmpdir"), "definitely-missing-" + System.nanoTime())))
    }
}
