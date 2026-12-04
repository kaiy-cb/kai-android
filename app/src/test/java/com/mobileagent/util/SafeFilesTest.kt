package com.mobileagent.util

import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.Paths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SafeFilesTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun normalDirectoryIncludesFilesAndSubdirectories() {
        val dir = temp.newFolder()
        File(dir, "a.txt").writeText("1")
        File(dir, "b.txt").writeText("2")
        assertTrue(File(dir, "nested").mkdir())
        assertEquals(listOf("a.txt", "b.txt", "nested"), SafeFiles.listNames(dir).sorted())
        assertTrue(SafeFiles.listFiles(dir).all { it.parentFile == dir })
    }

    @Test
    fun specialNamesArePreservedWithoutShellParsing() {
        val dir = temp.newFolder()
        val names = listOf("正常中文.txt", "手机📱.txt", "a b.txt", "-option", ".hidden", "single'quote", "real\uFFFD.txt")
        names.forEach { File(dir, it).writeText("ok") }
        val listed = SafeFiles.listFiles(dir)
        assertEquals(names.sorted(), listed.map { it.name }.sorted())
        assertTrue(listed.all { it.readText() == "ok" })
    }

    @Test
    fun listingDoesNotCallTheUnsafeFileListingApi() {
        val dir = temp.newFolder()
        File(dir, "good.txt").writeText("ok")
        var unsafeListingCalled = false
        val guarded = object : File(dir.path) {
            override fun list(): Array<String>? {
                unsafeListingCalled = true
                error("File.list must not be used")
            }
            override fun listFiles(): Array<File>? {
                unsafeListingCalled = true
                error("File.listFiles must not be used")
            }
        }
        assertEquals(listOf("good.txt"), SafeFiles.listNames(guarded))
        assertFalse(unsafeListingCalled)
    }

    @Test
    fun missingAndNullDirectoriesYieldEmpty() {
        assertTrue(SafeFiles.listFiles(File(temp.root, "nope")).isEmpty())
        assertTrue(SafeFiles.listFiles(null).isEmpty())
    }

    @Test
    fun fileInsteadOfDirectoryYieldsEmpty() {
        val file = temp.newFile("a.txt")
        assertTrue(SafeFiles.listFiles(file).isEmpty())
    }

    @Test
    fun invalidPathYieldsEmpty() {
        assertTrue(SafeFiles.listFiles(File(temp.root, "invalid\u0000name")).isEmpty())
    }

    @Test
    fun newlineAndTabNamesStayWholeOnUnix() {
        assumeTrue("Windows forbids these filename characters", File.separatorChar == '/')
        val dir = temp.newFolder()
        val names = listOf("line\nbreak.txt", "tab\tname.txt", "quote\"name.txt")
        names.forEach { File(dir, it).writeText("ok") }
        assertEquals(names.sorted(), SafeFiles.listNames(dir).sorted())
    }

    @Test
    fun malformedUnixNameIsSkippedWithoutAliasingAValidReplacementName() {
        assumeTrue("Raw byte filenames require a Unix filesystem", File.separatorChar == '/')
        val dir = temp.newFolder()
        File(dir, "good.txt").writeText("ok")
        // Unix Paths.get(URI) decodes percent escapes to raw bytes, unlike making a String
        // from ISO-8859-1 and writing it, which only creates a valid re-encoded filename.
        val malformed = Paths.get(URI.create(dir.toURI().toASCIIString() + "%E9%A9%B1%E5%8A%4D%54%32"))
        assertNotEquals(malformed, malformed.toFile().toPath())
        try {
            Files.write(malformed, byteArrayOf(1))
            val replacementName = malformed.fileName.toString()
            File(dir, replacementName).writeText("valid replacement name")
            val listed = SafeFiles.listFiles(dir)
            assertEquals(listOf("good.txt", replacementName).sorted(), listed.map { it.name }.sorted())
            assertEquals("valid replacement name", listed.single { it.name == replacementName }.readText())
        } finally {
            // File cannot represent this raw name; remove it through its original Path.
            Files.deleteIfExists(malformed)
        }
    }
}
