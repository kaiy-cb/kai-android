package com.mobileagent.tools.apk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 改包补丁流水线（P0④）：补丁解析 + 命令顺序（顺序错了会白跑十分钟）。 */
class RepackLabPatchTest {

    @Test
    fun `parses edits and ignores blanks and comments`() {
        val edits = RepackLab.parseEdits(
            """
            # 注释
            smali/com/x/A.smali|const/4 v0, 0x0|const/4 v0, 0x1

            classes*.smali|foo|bar
            """.trimIndent(),
        )!!
        assertEquals(2, edits.size)
        assertEquals("smali/com/x/A.smali", edits[0].glob)
        assertEquals("foo", edits[1].from)
    }

    @Test
    fun `rejects malformed edits`() {
        assertNull(RepackLab.parseEdits("only-two|fields"))
        assertNull(RepackLab.parseEdits("   \n# x\n"))
    }

    @Test
    fun `sed escaping protects separator and special chars`() {
        assertEquals("a\\|b", RepackLab.sedEscape("a|b"))
        assertEquals("a&b", RepackLab.sedEscape("a&b").replace("\\&", "&"))
        assertTrue(RepackLab.sedEscape("a\\b").contains("\\\\"))
    }

    @Test
    fun `patch commands run unpack, sed, rebuild, sign in order`() {
        val cmds = RepackLab.patchCommands(
            "/sdcard/work",
            "/sdcard/base.apk",
            listOf(RepackLab.Edit("*.smali", "getprop ro.product.cpu.abi", "getprop x")),
        )
        val joined = cmds.joinToString("\n")
        assertTrue(joined.contains("apktool d -f -o out"))
        assertTrue(joined.contains("-exec sed -i"))
        assertTrue(joined.contains("apktool b out -o patched.apk"))
        assertTrue(joined.contains("apksigner sign"))
        assertTrue(joined.contains("apksigner verify"))
        assertTrue(joined.contains("signed_patched.apk"))
        assertTrue("解包必须在替换之前", joined.indexOf("apktool d") < joined.indexOf("sed -i"))
        assertTrue("回编必须在替换之后", joined.indexOf("sed -i") < joined.indexOf("apktool b"))
    }

    // ---- so_patch（2026-11-16 逆向 P0④ v2）----

    @Test
    fun `parses so edits with offsets and hex bytes`() {
        val edits = RepackLab.parseSoEdits(
            """
            # NOP 掉 arm64 的一个 BL
            libgame.so|0x1234|1f2003d5
            libsec.so|4660|90
            """.trimIndent(),
        )!!
        assertEquals(2, edits.size)
        assertEquals("libgame.so", edits[0].lib)
        assertEquals("1234", edits[0].offset)
        assertEquals("1f2003d5", edits[0].hex)
        assertEquals("4660", edits[1].offset)
    }

    @Test
    fun `rejects malformed so edits`() {
        assertNull(RepackLab.parseSoEdits("libgame.so|notanoffset|1f2003d5"))
        assertNull(RepackLab.parseSoEdits("libgame.so|0x1234|xyz")) // 非十六进制
        assertNull(RepackLab.parseSoEdits("libgame.so|0x1234|1f2")) // 奇数位
        assertNull(RepackLab.parseSoEdits("lib/arm64/libgame.so|0x1|90")) // 路径只允许文件名
        assertNull(RepackLab.parseSoEdits("../libgame.so|0x1|90"))
        assertNull(RepackLab.parseSoEdits("  \n# only comment\n"))
    }

    @Test
    fun `so patch commands unzip, r2 write, repack, align, sign in order`() {
        val cmds = RepackLab.soPatchCommands(
            "/sdcard/work",
            "/sdcard/base.apk",
            listOf(RepackLab.SoEdit("libgame.so", "1234", "1f2003d5")),
        )
        val joined = cmds.joinToString("\n")
        assertTrue(joined.contains("unzip -q -o '/sdcard/base.apk' -d sp_out"))
        assertTrue("r2 按文件偏移寻址", joined.contains("e io.va=false"))
        assertTrue("写十六进制到指定偏移", joined.contains("s 0x1234; wx 1f2003d5"))
        assertTrue("补丁前要看原字节", joined.contains("before:"))
        assertTrue("补丁后要回看字节", joined.contains("after:"))
        assertTrue("resources.arsc 免压缩（targetSdk 30+ 硬要求）", joined.contains("-0 ../unsigned_so.apk resources.arsc"))
        assertTrue(joined.contains("zipalign -f 4"))
        assertTrue(joined.contains("apksigner sign"))
        assertTrue(joined.contains("signed_so_patched.apk"))
        val iUnzip = joined.indexOf("unzip -q -o")
        val iR2 = joined.indexOf("wx 1f2003d5")
        val iZip = joined.indexOf("unsigned_so.apk .")
        val iAlign = joined.indexOf("zipalign -f 4")
        val iSign = joined.indexOf("apksigner sign")
        assertTrue("解包→patch→回编→对齐→签名 顺序不可乱", iUnzip < iR2 && iR2 < iZip && iZip < iAlign && iAlign < iSign)
    }
}
