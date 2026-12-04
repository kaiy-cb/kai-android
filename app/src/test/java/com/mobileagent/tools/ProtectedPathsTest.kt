package com.mobileagent.tools

import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 受保护路径：Agent 的文件工具不能写权限规则/记忆/审计日志。 */
class ProtectedPathsTest {

    private val root = Files.createTempDirectory("kai-files").toFile()

    @Test
    fun protectedAgentFiles() {
        assertTrue(ProtectedPaths.isProtectedPath(root, root.resolve("permissions.txt").path))
        assertTrue(ProtectedPaths.isProtectedPath(root, root.resolve("experience/preferences.md").path))
        assertTrue(ProtectedPaths.isProtectedPath(root, root.resolve("audit/tools.log").path))
    }

    @Test
    fun normalUserContentIsAllowed() {
        assertFalse(ProtectedPaths.isProtectedPath(root, root.resolve("skills/demo/SKILL.md").path))
        assertFalse(ProtectedPaths.isProtectedPath(root, root.resolve("mcp/demo/server.json").path))
        assertFalse(ProtectedPaths.isProtectedPath(root, root.resolve("notes/a.md").path))
        assertFalse(ProtectedPaths.isProtectedPath(root, root.resolve("bin/tool/tool").path))
    }

    @Test
    fun pathTraversalCannotEscape() {
        assertFalse(
            ProtectedPaths.isProtectedPath(root, root.resolve("..").resolve("permissions.txt").path),
        )
        assertFalse(
            ProtectedPaths.isProtectedPath(
                root,
                root.resolve("experience").resolve("..").resolve("skills/a").path,
            ),
        )
    }

    @Test
    fun similarNamesAreNotProtected() {
        assertFalse(ProtectedPaths.isProtectedPath(root, root.resolve("permissions.txt.bak").path))
        assertFalse(ProtectedPaths.isProtectedPath(root, root.resolve("experience2/x.md").path))
        assertFalse(ProtectedPaths.isProtectedPath(root, root.resolve("audit2/tools.log").path))
    }

    // ---------- 自动加载/执行目录（审计 P0-2：PATH/MCP/技能注入） ----------

    @Test
    fun autoLoadedDirsAreFlagged() {
        assertTrue(ProtectedPaths.isAutoLoadedPath(root, root.resolve("bin/frida/frida-server").path))
        assertTrue(ProtectedPaths.isAutoLoadedPath(root, root.resolve("mcp/x/server.json").path))
        assertTrue(ProtectedPaths.isAutoLoadedPath(root, root.resolve("skills/demo/SKILL.md").path))
    }

    @Test
    fun normalDirsAreNotAutoLoaded() {
        assertFalse(ProtectedPaths.isAutoLoadedPath(root, root.resolve("notes/a.md").path))
        assertFalse(ProtectedPaths.isAutoLoadedPath(root, root.resolve("permissions.txt").path))
        assertFalse(
            ProtectedPaths.isAutoLoadedPath(root, root.resolve("..").resolve("bin/x").path),
        )
    }
}
