package com.mobileagent.util

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.GZIPOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * tar.gz 解压器回归（内置 Linux 环境安装器用）：
 * 真机 tar.gz 由 Ubuntu 官方产出，但解压器必须能处理恶意/异常输入 —— 这些用例把
 * 「防穿越」「符号链接逃逸」「长名」等安全边界全部锁死。
 */
class TarGzExtractorTest {

    private val tmp = File(System.getProperty("java.io.tmpdir"), "tar-test-" + UUID.randomUUID())
    private val dest = File(tmp, "out")

    @After
    fun cleanup() {
        tmp.deleteRecursively()
    }

    /** 测试用假 Linker：记录调用（Windows 上真建符号链接需要特权，不能测真实创建）。 */
    private class FakeLinker : TarGzExtractor.Linker {
        val symlinks = mutableListOf<Pair<String, String>>()
        val hardlinks = mutableListOf<Pair<String, String>>()
        var failHardlink = false

        override fun symlink(target: String, link: File) {
            symlinks.add(target to link.absolutePath)
        }

        override fun hardlink(target: File, link: File) {
            if (failHardlink) throw java.io.IOException("injected failure")
            hardlinks.add(target.absolutePath to link.absolutePath)
        }
    }

    // ---------- tar 构造工具（ustar 头 + 校验和） ----------

    private fun header(name: String, size: Long, mode: Int, type: Char, linkName: String = "", prefix: String = ""): ByteArray {
        val h = ByteArray(512)
        writeStr(h, 0, 100, name)
        writeOctal(h, 100, 8, mode.toLong())
        writeOctal(h, 108, 8, 0)          // uid
        writeOctal(h, 116, 8, 0)          // gid
        writeOctal(h, 124, 12, size)
        writeOctal(h, 136, 12, 0)         // mtime
        h[156] = type.code.toByte()
        writeStr(h, 157, 100, linkName)
        writeStr(h, 257, 6, "ustar")      // magic
        writeStr(h, 263, 2, "00")         // version
        if (prefix.isNotEmpty()) writeStr(h, 345, 155, prefix)
        // checksum：先全部置空格再计算
        for (i in 148 until 156) h[i] = ' '.code.toByte()
        val sum = h.sumOf { it.toInt() and 0xFF }
        writeStr(h, 148, 7, String.format("%06o", sum))
        h[154] = 0
        h[155] = ' '.code.toByte()
        return h
    }

    private fun writeStr(buf: ByteArray, off: Int, len: Int, s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        System.arraycopy(b, 0, buf, off, minOf(b.size, len))
    }

    private fun writeOctal(buf: ByteArray, off: Int, len: Int, v: Long) {
        writeStr(buf, off, len - 1, String.format("%0${len - 1}o", v))
        buf[off + len - 1] = 0
    }

    private fun tar(vararg entries: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        entries.forEach { out.write(it) }
        out.write(ByteArray(1024)) // 结尾两个零块
        return out.toByteArray()
    }

    private fun fileEntry(name: String, content: String, mode: Int = 0b110_100_100): ByteArray {
        val data = content.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        out.write(header(name, data.size.toLong(), mode, '0'))
        out.write(data)
        val pad = (512 - data.size % 512) % 512
        out.write(ByteArray(pad))
        return out.toByteArray()
    }

    private fun dirEntry(name: String, mode: Int = 0b111_101_101): ByteArray = header(name, 0, mode, '5')

    private fun symEntry(name: String, target: String): ByteArray = header(name, 0, 0b111_101_101, '2', target)

    private fun hardEntry(name: String, target: String): ByteArray = header(name, 0, 0b110_100_100, '1', target)

    private fun gz(raw: ByteArray): ByteArrayInputStream {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(raw) }
        return ByteArrayInputStream(bos.toByteArray())
    }

    // ---------- 用例 ----------

    @Test
    fun `extracts files dirs and content`() {
        val tar = tar(
            dirEntry("./usr/"),
            dirEntry("./usr/bin/"),
            fileEntry("./usr/bin/hello.txt", "hi-kai"),
            fileEntry("./etc/os-release", "NAME=Ubuntu"),
        )
        val stats = TarGzExtractor.extract(gz(tar), dest, stripComponents = 0, linker = FakeLinker())
        assertEquals(2, stats.files)
        assertEquals(2, stats.dirs)
        assertEquals("hi-kai", File(dest, "usr/bin/hello.txt").readText())
        assertEquals("NAME=Ubuntu", File(dest, "etc/os-release").readText())
    }

    @Test
    fun `strips leading components for proot-like layout`() {
        // proot 包结构是 root/bin/proot —— strip 1 应落成 bin/proot
        val tar = tar(dirEntry("root/bin/"), fileEntry("root/bin/proot", "ELF"))
        val stats = TarGzExtractor.extract(gz(tar), dest, stripComponents = 1, linker = FakeLinker())
        assertEquals(1, stats.files)
        assertTrue(File(dest, "bin/proot").isFile)
        assertFalse(File(dest, "root").exists())
    }

    @Test
    fun `symlinks are created with original target`() {
        val fake = FakeLinker()
        val tar = tar(fileEntry("./usr/bin/mawk", "#!/bin/sh"), symEntry("./bin", "usr/bin"))
        val stats = TarGzExtractor.extract(gz(tar), dest, linker = fake)
        assertEquals(1, stats.symlinks)
        assertEquals(1, fake.symlinks.size)
        assertEquals("usr/bin", fake.symlinks[0].first)
        assertTrue(fake.symlinks[0].second.endsWith(File.separator + "bin"))
    }

    @Test
    fun `rejects path traversal entries`() {
        val tar = tar(
            fileEntry("../evil.txt", "gotcha"),
            fileEntry("./ok.txt", "fine"),
        )
        val stats = TarGzExtractor.extract(gz(tar), dest, linker = FakeLinker())
        assertEquals(1, stats.files)
        assertEquals(1, stats.skipped)
        assertFalse(File(tmp, "evil.txt").exists())
        assertFalse(File(dest.parentFile, "evil.txt").exists())
        assertTrue(File(dest, "ok.txt").isFile)
    }

    @Test
    fun `rejects absolute path entries`() {
        val stats = TarGzExtractor.extract(gz(tar(fileEntry("/data/evil.txt", "x"))), dest, linker = FakeLinker())
        assertEquals(0, stats.files)
        assertEquals(1, stats.skipped)
    }

    @Test
    fun `honours gnu long names`() {
        val longName = "./usr/lib/deep/" + "x".repeat(120) + "/file.txt"
        val out = ByteArrayOutputStream()
        val buf = longName.toByteArray(Charsets.UTF_8)
        out.write(header("././@LongLink", buf.size.toLong(), 0b110_100_100, 'L'))
        out.write(buf)
        out.write(ByteArray((512 - buf.size % 512) % 512))
        out.write(fileEntry("./short.txt", "content-of-long"))
        val stats = TarGzExtractor.extract(gz(tar(out.toByteArray())), dest, linker = FakeLinker())
        assertEquals(1, stats.files)
        assertEquals("content-of-long", File(dest, longName.removePrefix("./")).readText())
    }

    @Test
    fun `honours pax path override`() {
        val real = "./usr/share/doc/real-name.txt"
        val record = "30 path=$real\n"
        val out = ByteArrayOutputStream()
        val rec = record.toByteArray(Charsets.UTF_8)
        out.write(header("./PaxHeaders/file", rec.size.toLong(), 0b110_100_100, 'x'))
        out.write(rec)
        out.write(ByteArray((512 - rec.size % 512) % 512))
        out.write(fileEntry("./fallback.txt", "pax-wins"))
        val stats = TarGzExtractor.extract(gz(tar(out.toByteArray())), dest, linker = FakeLinker())
        assertEquals(1, stats.files)
        assertEquals("pax-wins", File(dest, real.removePrefix("./")).readText())
    }

    @Test
    fun `hardlink falls back to copy when linker fails`() {
        val fake = FakeLinker().apply { failHardlink = true }
        val tar = tar(fileEntry("./usr/bin/perl", "perl-bin"), hardEntry("./usr/bin/perl5.38.2", "./usr/bin/perl"))
        val stats = TarGzExtractor.extract(gz(tar), dest, linker = fake)
        assertEquals(0, stats.hardlinks)
        assertEquals(2, stats.files)     // perl 本体 + 兜底复制出来的 perl5.38.2
        assertEquals("perl-bin", File(dest, "usr/bin/perl5.38.2").readText()) // 复制兜底成功
    }

    @Test
    fun `unknown types are skipped without corrupting the stream`() {
        val charDev = header("./dev/console", 0, 0b110_100_100, '3')  // 设备节点
        val tar = tar(charDev, fileEntry("./after.txt", "still-here"))
        val stats = TarGzExtractor.extract(gz(tar), dest, linker = FakeLinker())
        assertEquals(1, stats.files)
        assertEquals(1, stats.skipped)
        assertEquals("still-here", File(dest, "after.txt").readText())
    }

    @Test
    fun `executable bit is applied when the platform supports it`() {
        val tar = tar(fileEntry("./bin/tool", "#!/bin/sh", mode = 0b111_101_101))
        TarGzExtractor.extract(gz(tar), dest, linker = FakeLinker())
        val f = File(dest, "bin/tool")
        assertTrue(f.isFile)
        if (!System.getProperty("os.name").lowercase().contains("windows")) {
            assertTrue("应保留可执行位", f.canExecute())
        }
    }
}
