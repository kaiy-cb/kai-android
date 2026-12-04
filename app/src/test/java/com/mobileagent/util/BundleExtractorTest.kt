package com.mobileagent.util

import java.io.File
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内容包解压器（zip / tar.gz 双格式）：
 * - 魔数识别正确（zip、gzip、不认识的内容）；
 * - zip 中文文件名：UTF-8 包正常；GBK 包（Windows 资源管理器压缩）自动兜底；
 * - 安全边界：`../` 穿越条目被拦、绝对路径被拦；macOS 垃圾（__MACOSX、.DS_Store）跳过；
 * - 嵌套目录（用户把 skills/ 文件夹本身压进去）解出来结构完整。
 */
class BundleExtractorTest {

    private fun makeZip(
        file: File,
        entries: List<Pair<String, String>>,
        charset: Charset = Charsets.UTF_8,
    ) {
        ZipOutputStream(file.outputStream(), charset).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                // 内容字节固定 UTF-8（真实场景：只有"文件名"受压缩工具编码影响，文件内容原样）
                zip.write(content.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
    }

    private fun tempDir(): File = File(
        System.getProperty("java.io.tmpdir"),
        "bundle_test_" + System.nanoTime(),
    ).apply { mkdirs() }

    @Test
    fun detectsAndExtractsUtf8Zip() {
        val dir = tempDir()
        try {
            val zip = File(dir, "a.zip")
            makeZip(
                zip,
                listOf(
                    "技能A/SKILL.md" to "# 技能A",
                    "技能A/references/note.md" to "ref",
                    "技能B/SKILL.md" to "# 技能B",
                ),
            )
            val dest = File(dir, "out")
            val result = BundleExtractor.extract(zip, dest)
            assertNotNull(result)
            assertEquals("zip", result!!.format)
            assertEquals(3, result.files)
            assertTrue(File(dest, "技能A/SKILL.md").isFile)
            assertTrue(File(dest, "技能A/references/note.md").isFile)
            assertTrue(File(dest, "技能B/SKILL.md").isFile)
            assertEquals("# 技能A", File(dest, "技能A/SKILL.md").readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun gbkZipFallsBackAndKeepsChineseNames() {
        val dir = tempDir()
        try {
            val zip = File(dir, "gbk.zip")
            // 模拟 Windows 资源管理器：ANSI(GBK) 编码且（在 Java 生成器下）不带 UTF-8 标志
            makeZip(zip, listOf("中文技能/SKILL.md" to "内容"), Charset.forName("GBK"))
            val dest = File(dir, "out")
            val result = BundleExtractor.extract(zip, dest)
            assertNotNull(result)
            assertTrue(
                "GBK 中文文件名必须恢复（不能是乱码）",
                File(dest, "中文技能/SKILL.md").isFile,
            )
            assertEquals("内容", File(dest, "中文技能/SKILL.md").readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun traversalEntriesAreSkipped() {
        val dir = tempDir()
        try {
            val zip = File(dir, "evil.zip")
            makeZip(
                zip,
                listOf(
                    "../outside.txt" to "pwned",
                    "/absolute.txt" to "pwned",
                    "ok/SKILL.md" to "fine",
                    "ok/../../escape.txt" to "pwned",
                ),
            )
            val dest = File(dir, "out")
            val result = BundleExtractor.extract(zip, dest)
            assertNotNull(result)
            assertEquals("只应解出 1 个合法文件", 1, result!!.files)
            assertTrue(result.skipped >= 3)
            assertTrue(File(dest, "ok/SKILL.md").isFile)
            // 上级目录里不许出现逃逸文件
            assertTrue(!File(dir.parentFile, "outside.txt").exists())
            assertTrue(!File(dir, "outside.txt").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun macOsJunkIsSkipped() {
        val dir = tempDir()
        try {
            val zip = File(dir, "mac.zip")
            makeZip(
                zip,
                listOf(
                    "__MACOSX/技能A/._SKILL.md" to "junk",
                    "技能A/.DS_Store" to "junk",
                    "技能A/SKILL.md" to "ok",
                ),
            )
            val dest = File(dir, "out")
            val result = BundleExtractor.extract(zip, dest)
            assertNotNull(result)
            assertEquals(1, result!!.files)
            assertTrue(File(dest, "技能A/SKILL.md").isFile)
            assertTrue(!File(dest, "__MACOSX").exists())
            assertTrue(!File(dest, "技能A/.DS_Store").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun nestedOuterFolderIsPreserved() {
        // 用户把 "skills" 文件夹本身压进了 zip：解出来后外层目录保留，
        // 由 findSkillDirs 负责穿透外层找技能（结构完整性归本测试）
        val dir = tempDir()
        try {
            val zip = File(dir, "outer.zip")
            makeZip(
                zip,
                listOf(
                    "skills/技能A/SKILL.md" to "a",
                    "skills/技能B/SKILL.md" to "b",
                ),
            )
            val dest = File(dir, "out")
            val result = BundleExtractor.extract(zip, dest)
            assertNotNull(result)
            assertTrue(File(dest, "skills/技能A/SKILL.md").isFile)
            assertTrue(File(dest, "skills/技能B/SKILL.md").isFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun unknownFormatReturnsNull() {
        val dir = tempDir()
        try {
            val f = File(dir, "x.bin")
            f.writeBytes("hello world, not a bundle".toByteArray())
            assertNull(BundleExtractor.extract(f, File(dir, "out")))
        } finally {
            dir.deleteRecursively()
        }
    }
}
