package com.mobileagent.tools.apk

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** DEX 头部修复（脱壳产物可用性）：signature=SHA-1(bytes[32..])，checksum=Adler32(bytes[12..])。 */
class DexFixerTest {

    private fun dex(size: Int = 256, seed: Byte = 7): ByteArray {
        val b = ByteArray(size) { (it * 31 + seed).toByte() }
        "dex\n035\u0000".toByteArray(Charsets.US_ASCII).copyInto(b)
        return b
    }

    @Test
    fun `patched dex passes verification`() {
        val raw = dex()
        assertFalse("原始假 dex 头部是坏的", DexFixer.verify(raw))
        val fixed = DexFixer.patched(raw)
        assertTrue(DexFixer.verify(fixed))
        assertTrue("magic 不变", fixed.copyOfRange(0, 4).contentEquals("dex\n".toByteArray(Charsets.US_ASCII)))
    }

    @Test
    fun `tampering after patch breaks verification`() {
        val fixed = DexFixer.patched(dex())
        fixed[200] = (fixed[200] + 1).toByte()
        assertFalse(DexFixer.verify(fixed))
    }

    @Test
    fun `fix directory only touches broken dex`() {
        val dir = Files.createTempDirectory("dex-fix").toFile()
        File(dir, "good.dex").writeBytes(DexFixer.patched(dex(seed = 1)))
        File(dir, "bad.dex").writeBytes(dex(seed = 2))
        File(dir, "note.txt").writeText("ignore")
        val r = DexFixer.fixDirectory(dir)
        assertEquals(1, r.fixed)
        assertEquals(1, r.alreadyOk)
        assertEquals(0, r.failed)
        assertTrue(DexFixer.verify(File(dir, "bad.dex").readBytes()))
        dir.deleteRecursively()
    }

    @Test
    fun `non dex file is rejected`() {
        val dir = Files.createTempDirectory("dex-fix2").toFile()
        val f = File(dir, "x.dex")
        f.writeText("not a dex")
        assertFalse(DexFixer.isDex(f.readBytes()))
        dir.deleteRecursively()
    }
}
