package com.mobileagent.tools.shell

import com.mobileagent.tools.Toolbox
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 审计 P0-9：**工具箱根目录不能进 PATH**。
 *
 * 旧实现把 `files/bin` 根无条件放在 PATH 首条：`cp payload files/bin/` 落一个叫 `ls`/`dumpsys`
 * 的文件后，之后同名命令都会先命中攻击者二进制。改成只放"含可执行文件的工具子目录"后，
 * 根目录里即使有散文件也不会被执行（启动时 `migrateFlatFiles` 还会把散文件收进子目录）。
 */
class ToolboxSafePathTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `safe path entries exclude the toolbox root`() {
        val root = tmp.newFolder("bin")
        val frida = File(root, "frida").apply { mkdirs() }
        File(frida, "frida-server").apply { writeText("elf"); setExecutable(true) }
        val entries = Toolbox.safePathEntries(root)
        assertFalse("工具箱根不能进 PATH（PATH 劫持面）", entries.contains(root.absolutePath))
        assertTrue("有可执行文件的工具子目录要进 PATH", entries.contains(frida.absolutePath))
    }

    @Test
    fun `legacy pathEntries keeps the root for compatibility`() {
        // pathEntries 是历史上被单测/界面使用的接口（包含根目录）；真实执行路径改用 safePathEntries。
        val root = tmp.newFolder("bin2")
        val entries = Toolbox.pathEntries(root)
        assertTrue(entries.contains(root.absolutePath))
    }

    @Test
    fun `nested bin folders with executables are included`() {
        val root = tmp.newFolder("bin3")
        val tool = File(root, "jadx").apply { mkdirs() }
        val nested = File(tool, "bin").apply { mkdirs() }
        File(nested, "jadx").apply { writeText("#!/bin/sh\n"); setExecutable(true) }
        val entries = Toolbox.safePathEntries(root)
        assertTrue(entries.contains(nested.absolutePath))
        // 工具目录本身没有直接可执行文件（只有 bin/ 子目录）：不加进去，减少 PATH 里的可执行面
        assertFalse(entries.contains(tool.absolutePath))
    }
}
