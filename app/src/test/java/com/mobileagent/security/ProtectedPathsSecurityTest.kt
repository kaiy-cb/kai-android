package com.mobileagent.security

import com.mobileagent.tools.ProtectedPaths
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SEC-04 / SEC-05 的路径保护（审计 P1）：
 * - `triggers/` 必须和 bin/mcp/skills 同级——里面的规则一命中通知就自动跑任务；
 * - 工作区指令文件（KAI.md/AGENTS.md/CLAUDE.md）会被自动注入 system prompt，
 *   写入等于跨轮提示词注入，需要单独的判定入口。
 *
 * 说明：`isAutoLoadedPath` / `isWorkspaceInstructionPath` 的**消费方**在 ShellTools 的写闸门
 * （另一个负责人的写域），本测试只锁 ProtectedPaths 的数据与纯逻辑。
 */
class ProtectedPathsSecurityTest {

    private val filesRoot = Files.createTempDirectory("kai-protected").toFile()

    @Test
    fun triggerRulesAreAutoLoaded() {
        assertTrue(
            "triggers/ 的规则会让通知自动执行任务（SEC-04），写入必须像 bin/mcp/skills 一样要审批",
            ProtectedPaths.isAutoLoadedPath(filesRoot, filesRoot.resolve("triggers/notifications.txt").path),
        )
        assertTrue(ProtectedPaths.isAutoLoadedPath(filesRoot, filesRoot.resolve("triggers/sub/rules.txt").path))
    }

    @Test
    fun oldAutoLoadedDirsStillCovered() {
        assertTrue(ProtectedPaths.isAutoLoadedPath(filesRoot, filesRoot.resolve("bin/tool/tool").path))
        assertTrue(ProtectedPaths.isAutoLoadedPath(filesRoot, filesRoot.resolve("mcp/x/server.json").path))
        assertTrue(ProtectedPaths.isAutoLoadedPath(filesRoot, filesRoot.resolve("skills/demo/SKILL.md").path))
    }

    @Test
    fun memoryFilesAreAutoLoaded() {
        // R2-P1：files/memory/MEMORY.md 在记忆开关打开时注入**每一轮** system prompt，
        // Agent 静默写入 = 跨会话持久化提示词注入（SEC-05 变体）
        assertTrue(
            "MEMORY.md 写入必须像 bin/mcp/skills/triggers 一样要审批",
            ProtectedPaths.isAutoLoadedPath(filesRoot, filesRoot.resolve("memory/MEMORY.md").path),
        )
        assertTrue(ProtectedPaths.isAutoLoadedPath(filesRoot, filesRoot.resolve("memory/").path))
        assertTrue(ProtectedPaths.isAutoLoadedPath(filesRoot, filesRoot.resolve("memory/sub/notes.md").path))
        assertFalse(
            "名字相似但不是该目录",
            ProtectedPaths.isAutoLoadedPath(filesRoot, filesRoot.resolve("memory2/MEMORY.md").path),
        )
    }

    @Test
    fun normalContentIsNotAutoLoaded() {
        assertFalse(ProtectedPaths.isAutoLoadedPath(filesRoot, filesRoot.resolve("notes/a.md").path))
        assertFalse(ProtectedPaths.isAutoLoadedPath(filesRoot, filesRoot.resolve("permissions.txt").path))
        assertFalse(
            "名字相似但不是该目录",
            ProtectedPaths.isAutoLoadedPath(filesRoot, filesRoot.resolve("triggers2/rules.txt").path),
        )
    }

    @Test
    fun workspaceInstructionFilesAreRecognized() {
        val workspace = Files.createTempDirectory("kai-ws").toFile()
        assertTrue(ProtectedPaths.isWorkspaceInstructionPath(workspace, workspace.resolve("KAI.md").path))
        assertTrue(ProtectedPaths.isWorkspaceInstructionPath(workspace, workspace.resolve("AGENTS.md").path))
        assertTrue(ProtectedPaths.isWorkspaceInstructionPath(workspace, workspace.resolve("CLAUDE.md").path))
        assertTrue(ProtectedPaths.isWorkspaceInstructionFileName("KAI.md"))
        assertFalse(ProtectedPaths.isWorkspaceInstructionFileName("kai.md"))
    }

    @Test
    fun workspaceInstructionOnlyAtRootAndInsideWorkspace() {
        val workspace = Files.createTempDirectory("kai-ws2").toFile()
        assertFalse(
            "只在工作区根目录的那一个才被注入",
            ProtectedPaths.isWorkspaceInstructionPath(workspace, workspace.resolve("docs/KAI.md").path),
        )
        assertFalse(
            "工作区之外的同名文件不是项目指令",
            ProtectedPaths.isWorkspaceInstructionPath(
                workspace,
                Files.createTempDirectory("kai-other").toFile().resolve("KAI.md").path,
            ),
        )
        assertFalse(ProtectedPaths.isWorkspaceInstructionPath(null, workspace.resolve("KAI.md").path))
    }
}
