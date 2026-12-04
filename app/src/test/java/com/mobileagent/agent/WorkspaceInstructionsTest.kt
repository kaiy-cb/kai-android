
package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 工作区级项目指令（KAI.md/AGENTS.md/CLAUDE.md）的读取优先级与边界。 */
class WorkspaceInstructionsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun nulAndBlankPathReturnNull() {
        assertNull(SystemPrompt.loadWorkspaceInstructions(null))
        assertNull(SystemPrompt.loadWorkspaceInstructions(""))
        assertNull(SystemPrompt.loadWorkspaceInstructions("   "))
    }

    @Test
    fun kaiMdWinsThenAgentsThenClaude() {
        val dir = tmp.newFolder("proj")
        java.io.File(dir, "AGENTS.md").writeText("agents 规则")
        java.io.File(dir, "CLAUDE.md").writeText("claude 规则")
        assertEquals("agents 规则", SystemPrompt.loadWorkspaceInstructions(dir.absolutePath)?.content)
        java.io.File(dir, "KAI.md").writeText("kai 规则")
        val loaded = SystemPrompt.loadWorkspaceInstructions(dir.absolutePath)
        assertEquals("kai 规则", loaded?.content)
        assertEquals("KAI.md", loaded?.fileName)
    }

    @Test
    fun emptyFileAndMissingDirReturnNull() {
        val dir = tmp.newFolder("empty")
        java.io.File(dir, "KAI.md").writeText("")
        assertNull(SystemPrompt.loadWorkspaceInstructions(dir.absolutePath))
        assertNull(SystemPrompt.loadWorkspaceInstructions(dir.absolutePath + "/nope"))
    }

    @Test
    fun oversizedFileTruncatedTo12k() {
        val dir = tmp.newFolder("big")
        java.io.File(dir, "KAI.md").writeText("x".repeat(50_000))
        assertEquals(12_000, SystemPrompt.loadWorkspaceInstructions(dir.absolutePath)?.content?.length)
    }

    @Test
    fun systemPromptContainsProjectInstructionsOnlyWithCloudPrompt() {
        // v3：本地不带规则文本；项目指令作为运行时数据，只在云端提示词就绪时注入
        val cloud = buildString {
            appendLine("# cloud")
            for (i in 1..9) appendLine("## s" + i + "\n" + "x".repeat(400))
            appendLine("## 运行时数据")
        }
        val prompt = SystemPrompt.build(
            deviceInfo = "测试设备",
            workspacePath = "/sdcard/Projects/demo",
            workspaceInstructions = SystemPrompt.WorkspaceInstructions("回答必须用中文", "KAI.md"),
            cloudBaseRules = cloud,
        )
        assert(prompt.contains("项目指令"))
        assert(prompt.contains("回答必须用中文"))
        assert(prompt.contains("KAI.md"))

        val noCloud = SystemPrompt.build(
            deviceInfo = "测试设备",
            workspacePath = "/sdcard/Projects/demo",
            workspaceInstructions = SystemPrompt.WorkspaceInstructions("回答必须用中文", "KAI.md"),
        )
        // 开源单机模式：没有云端规则时给最小提示，但最小提示不注入工作区项目指令（保持精简）。
        assertTrue("最小提示仍应非空（单机可用）", noCloud.isNotEmpty())
        assertFalse("最小提示不该注入项目指令正文", noCloud.contains("回答必须用中文"))
    }
}
