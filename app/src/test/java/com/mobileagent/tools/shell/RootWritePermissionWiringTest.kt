package com.mobileagent.tools.shell

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 真机根因回归（2026-11-08）：write_file 回退到 root 写入时，文件属主 root/0600，
 * App 进程读不到 → preview_html 超时、read_file 也可能失败。root 写后必须 chmod 644。
 */
class RootWritePermissionWiringTest {

    @Test
    fun `root write path chmods the file readable`() {
        val src = listOf(
            File("src/main/java/com/mobileagent/tools/shell/ShellTools.kt"),
            File("app/src/main/java/com/mobileagent/tools/shell/ShellTools.kt"),
        ).firstOrNull { it.isFile }?.readText() ?: error("找不到 ShellTools.kt")
        assertTrue("root 写文件后必须 chmod 644", src.contains("chmod 644"))
        assertTrue(
            "chmod 必须紧跟在 base64 写入命令里",
            Regex("base64 -d > .*chmod 644").containsMatchIn(src),
        )
        assertTrue("root 写后要检测 App 可读性并提示", src.contains("App 直读不可用"))
    }

    @Test
    fun `preview falls back to root cat when direct read fails`() {
        val src = listOf(
            File("src/main/java/com/mobileagent/tools/ui/PreviewHtmlTool.kt"),
            File("app/src/main/java/com/mobileagent/tools/ui/PreviewHtmlTool.kt"),
        ).firstOrNull { it.isFile }?.readText() ?: error("找不到 PreviewHtmlTool.kt")
        assertTrue("必须注入 ShellExecutor", src.contains("private val shell: com.mobileagent.execution.ShellExecutor"))
        assertTrue("直读失败必须走 root cat", src.contains("cat ") && src.contains("asRoot = true"))
    }
}
