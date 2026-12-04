package com.mobileagent.tools

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 工具箱目录规范（用户要求：一个工具一个文件夹，别全平铺在 bin/ 下）：
 * - 文件名 → 归属工具（frida-server-17.2 → frida）；
 * - 迁移把散落文件收进各自的文件夹，并把脚本里写死的旧绝对路径改掉；
 * - PATH 要包含"有可执行文件的工具目录"，这样装完还能按名字调用。
 */
class ToolboxTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun toolKeyGroupsFilesOfTheSameTool() {
        assertEquals("frida", Toolbox.toolKey("frida-server-17.23.3-android-arm64.xz"))
        assertEquals("frida", Toolbox.toolKey("frida-env.sh"))
        assertEquals("frida", Toolbox.toolKey("FRIDA-README.txt"))
        assertEquals("busybox", Toolbox.toolKey("busybox"))
        assertEquals("binutils", Toolbox.toolKey("binutils_2.47_aarch64.deb"))
        assertEquals("zlib", Toolbox.toolKey("zlib_1.3.2_aarch64.deb"))
    }

    @Test
    fun migrateMovesLooseFilesIntoTheirOwnFolders() {
        val root = tmp.newFolder("bin")
        File(root, "frida-server").writeText("binary")
        File(root, "frida-env.sh").writeText("#!/system/bin/sh\n")
        File(root, "busybox").writeText("bb")
        val moved = Toolbox.migrateFlatFiles(root)
        println("moved=" + moved.map { it.first + " -> " + it.second.absolutePath })
        println("left=" + root.listFiles()!!.map { it.name })
        assertEquals(3, moved.size)
        assertTrue(File(root, "frida/frida-server").isFile)
        assertTrue(File(root, "frida/frida-env.sh").isFile)
        assertTrue(File(root, "busybox/busybox").isFile)
        assertFalse("根目录不该再留散文件", root.listFiles()!!.any { it.isFile })
    }

    @Test
    fun migrateRewritesHardcodedPathsInsideScripts() {
        val root = tmp.newFolder("bin2")
        val server = File(root, "frida-server")
        server.writeText("elf")
        val env = File(root, "frida-env.sh")
        env.writeText("#!/system/bin/sh\nSRV=" + server.absolutePath + "\n")
        Toolbox.migrateFlatFiles(root)
        val text = File(root, "frida/frida-env.sh").readText()
        assertTrue("脚本里的旧路径要改写成新路径", text.contains(File(root, "frida/frida-server").absolutePath))
        assertFalse("旧路径不该再出现", text.contains("SRV=" + server.absolutePath))
    }

    @Test
    fun migrationGroupsNamesSharingAToolPrefix() {
        val root = tmp.newFolder("bin4")
        File(root, "frida-server").writeText("elf")
        File(root, "fridactl").writeText("#!/system/bin/sh\n")
        File(root, "busybox").writeText("bb")
        Toolbox.migrateFlatFiles(root)
        assertTrue("fridactl 应该跟 frida-server 同一个文件夹", File(root, "frida/fridactl").isFile)
        assertTrue(File(root, "frida/frida-server").isFile)
        assertTrue(File(root, "busybox/busybox").isFile)
    }

    @Test
    fun pathEntriesOnlyIncludeToolFoldersWithExecutables() {
        val root = tmp.newFolder("bin3")
        val frida = File(root, "frida").apply { mkdirs() }
        File(frida, "frida-server").apply { writeText("x"); setExecutable(true) }
        val docs = File(root, "docs").apply { mkdirs() }
        File(docs, "readme.txt").writeText("x")
        val entries = Toolbox.pathEntries(root)
        assertTrue(entries.contains(root.absolutePath))
        assertTrue("有可执行文件的工具目录要进 PATH", entries.contains(frida.absolutePath))
        // Windows 上 File.canExecute() 对任何可读文件都返回 true（没有 exec 位），这条只能在本机不校验
        if (!System.getProperty("os.name").orEmpty().lowercase().contains("win")) {
            assertFalse("没可执行文件的目录不必进 PATH", entries.contains(docs.absolutePath))
        }
    }
}
