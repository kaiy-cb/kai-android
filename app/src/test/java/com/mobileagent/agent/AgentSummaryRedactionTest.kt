package com.mobileagent.agent

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 复审：结构化总结落库前必须脱敏（Lead 点名：problem/reason 里可能带 sk-... Key，
 * 会写进 DB/聊天/导出/云同步）；工具输出全文的保留策略（每会话 N 个 + 7 天）。
 */
class AgentSummaryRedactionTest {

    @Test
    fun `structured summary redacts api keys`() {
        val msg = AgentLoop.buildStructuredSummary(
            title = "本轮未完成",
            lastText = null,
            steps = 3,
            problem = "HTTP 400: Incorrect API key provided: sk-proj-AbCdEfGhIjKlMnOp12345678",
            nextStep = "换一个 Key",
        )
        assertFalse("原始 Key 绝不能进 DB/聊天", msg.contains("sk-proj-AbCdEfGhIjKlMnOp12345678"))
        assertTrue(msg.contains("[已脱敏]"))
    }

    @Test
    fun `redaction also applies when the message is chinese`() {
        // 中文文案 + Key 混排：SensitiveRedactor 是正则规则，不依赖是否中文
        val msg = AgentLoop.buildStructuredSummary(
            title = "本轮未完成",
            lastText = "已配置好渠道 sk-abc123456789012345",
            steps = 1,
            problem = "鉴权失败：Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abcdefghijklmnop",
            nextStep = "到设置里换 Key",
        )
        assertFalse(msg.contains("sk-abc123456789012345"))
        assertFalse(msg.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertTrue(msg.contains("已脱敏"))
    }

    @Test
    fun `negative steps are clamped and empty problem gets a fallback`() {
        val msg = AgentLoop.buildStructuredSummary("", null, -5, "", "")
        assertTrue(msg.contains("已执行 0 步"))
        assertTrue(msg.contains("未知原因"))
        assertTrue(msg.contains("继续"))
        assertTrue(msg.startsWith("## 本轮未完成"))
    }

    @Test
    fun `tool output retention deletes expired and excess files`() {
        val now = 1_700_000_000_000L
        val day = 24L * 60 * 60 * 1000
        val files = listOf(
            "/x/old.txt" to now - 8 * day,
            "/x/a.txt" to now - 1 * 1000,
            "/x/b.txt" to now - 2 * 1000,
            "/x/c.txt" to now - 3 * 1000,
        )
        val victims = AgentLoop.toolOutputsToDelete(files, now, maxFiles = 2, retentionMs = 7 * day)
        assertTrue("过期文件要删", victims.contains("/x/old.txt"))
        assertTrue("超出数量上限的最旧文件要删", victims.contains("/x/c.txt"))
        assertFalse("最近的两个保留", victims.contains("/x/a.txt"))
        assertFalse(victims.contains("/x/b.txt"))
    }

    @Test
    fun `prune actually removes files from disk`() {
        val dir = java.nio.file.Files.createTempDirectory("kai-tool-out").toFile()
        try {
            val old = File(dir, "old.txt").apply { writeText("x") }
            old.setLastModified(System.currentTimeMillis() - 8L * 24 * 60 * 60 * 1000)
            val fresh = File(dir, "fresh.txt").apply { writeText("y") }
            AgentLoop.pruneToolOutputs(dir)
            assertFalse("过期文件应被删除", old.exists())
            assertTrue("新文件保留", fresh.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `toolOutputsToDelete returns nothing when within limits`() {
        val now = 1_700_000_000_000L
        val files = listOf("/x/a.txt" to now, "/x/b.txt" to now - 1000)
        assertEquals(emptyList<String>(), AgentLoop.toolOutputsToDelete(files, now, maxFiles = 10, retentionMs = 7 * 24 * 60 * 60 * 1000L))
        assertNotNull(AgentLoop.toolOutputsToDelete(emptyList(), now))
    }
}
