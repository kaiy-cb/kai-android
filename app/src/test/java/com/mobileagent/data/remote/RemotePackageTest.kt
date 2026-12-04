package com.mobileagent.data.remote

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemotePackageTest {

    private fun zipOf(vararg entries: Pair<String, String>): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        return bos.toByteArray()
    }

    @Test
    fun ownerSlashRepoExpandsToGithubArchiveWithMainFirst() {
        val urls = RemotePackage.candidates("anthropics/skills")
        assertEquals(2, urls.size)
        assertTrue(urls[0].contains("codeload.github.com/anthropics/skills"))
        assertTrue(urls[0].endsWith("/main"))
        assertTrue(urls[1].endsWith("/master"))
    }

    @Test
    fun githubRepoPageAlsoBecomesArchive() {
        val urls = RemotePackage.candidates("https://github.com/anthropics/skills")
        assertTrue(urls.first().startsWith("https://codeload.github.com/"))
    }

    @Test
    fun giteeRepoUsesGiteeArchive() {
        val urls = RemotePackage.candidates("https://gitee.com/someone/skills")
        assertTrue(urls.first().startsWith("https://gitee.com/someone/skills/repository/archive/"))
    }

    @Test
    fun directZipLinkIsKeptAsIs() {
        val url = "https://example.com/pack/skills.zip"
        assertEquals(listOf(url), RemotePackage.candidates(url))
    }

    @Test
    fun localPathAndFileUrlAreKept() {
        assertEquals(listOf("/sdcard/Download/a.zip"), RemotePackage.candidates("/sdcard/Download/a.zip"))
        assertEquals(listOf("file:///sdcard/Download/a.zip"), RemotePackage.candidates("file:///sdcard/Download/a.zip"))
    }

    @Test
    fun garbageInputYieldsNothing() {
        assertTrue(RemotePackage.candidates("   ").isEmpty())
        assertTrue(RemotePackage.candidates("随便写点什么").isEmpty())
    }

    @Test
    fun unzipKeepsTextFilesOnly() {
        val files = RemotePackage.unzip(
            zipOf(
                "skills/pdf/SKILL.md" to "---\nname: pdf\n---\nbody",
                "skills/pdf/logo.png" to "\u0000\u0001binary",
                "README.txt" to "hello",
            ),
        )
        assertEquals(setOf("skills/pdf/SKILL.md", "README.txt"), files.keys)
    }

    @Test
    fun skillContentsPrefersSkillMd() {
        val files = mapOf(
            "repo-main/skills/a/SKILL.md" to "---\nname: a\ndescription: A\n---\ndo a",
            "repo-main/skills/b/SKILL.md" to "---\nname: b\n---\ndo b",
            "repo-main/OTHER.md" to "---\nname: other\n---\nx",
        )
        assertEquals(listOf("---\nname: a\ndescription: A\n---\ndo a", "---\nname: b\n---\ndo b"), RemotePackage.skillContents(files))
    }

    @Test
    fun skillContentsFallsBackToFrontmatterMarkdown() {
        val files = mapOf(
            "doc.md" to "---\nname: from-frontmatter\ndescription: d\n---\nbody",
            "plain.md" to "# 只是文档",
        )
        assertEquals(listOf("---\nname: from-frontmatter\ndescription: d\n---\nbody"), RemotePackage.skillContents(files))
    }

    @Test
    fun mcpJsonFindsServersBlock() {
        val files = mapOf(
            "repo-main/.mcp.json" to "{\"mcpServers\": {\"fs\": {\"url\": \"https://x/mcp\"}}}",
            "repo-main/package.json" to "{\"name\": \"x\"}",
        )
        assertEquals(1, RemotePackage.mcpJson(files).size)
        assertTrue(RemotePackage.mcpJson(files).first().contains("mcpServers"))
    }

    @Test
    fun isZipDetectsZipMagic() {
        assertTrue(RemotePackage.isZip(zipOf("a.md" to "x")))
        assertFalse(RemotePackage.isZip("hello".toByteArray()))
    }
}
