package com.mobileagent.ui.chat

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Memory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileLinksTest {

    @Test
    fun extractsAbsolutePathsWithKnownExtensions() {
        val text = "已生成 /sdcard/Download/neon-survivor.html 和 /storage/emulated/0/Documents/notes.md"
        assertEquals(
            listOf("/sdcard/Download/neon-survivor.html", "/storage/emulated/0/Documents/notes.md"),
            FileLinks.extract(text),
        )
    }

    @Test
    fun ignoresProseAndDuplicatePaths() {
        val text = "看 /sdcard/a/b.txt 以及 /sdcard/a/b.txt，其它 /usr/bin/python 不算"
        assertEquals(listOf("/sdcard/a/b.txt"), FileLinks.extract(text))
    }

    @Test
    fun stripsTrailingChinesePunctuationAndQuotes() {
        val text = "路径是「/sdcard/Download/report.pdf」，另外 /sdcard/x.zip。"
        assertEquals(listOf("/sdcard/Download/report.pdf", "/sdcard/x.zip"), FileLinks.extract(text))
    }

    @Test
    fun doesNotTruncateLongerExtensions() {
        // 名单里同时有 .h 和 .html / .ts 和 .tsx：惰性匹配会把 ".html" 截成 ".h"、
        // 把 ".tsx" 截成 ".ts"（真 bug，靠"扩展名后不能再跟字母"这条边界修掉）
        assertEquals(
            listOf("/sdcard/a/page.html", "/sdcard/b/App.tsx", "/sdcard/c/main.kt"),
            FileLinks.extract("看 /sdcard/a/page.html 和 /sdcard/b/App.tsx 以及 /sdcard/c/main.kt"),
        )
    }

    @Test
    fun doesNotInventPathsAfterAHyphen() {
        // "neon-survivor.html" 曾被抽出假的 "-survivor.html"
        val got = FileLinks.extract("生成了 /sdcard/Download/neon-survivor.html")
        assertEquals(listOf("/sdcard/Download/neon-survivor.html"), got)
    }

    @Test
    fun capsAtTwelvePaths() {
        val text = (1..15).joinToString(" ") { "/sdcard/f$it.txt" }
        assertEquals(12, FileLinks.extract(text).size)
    }

    @Test
    fun noPathsYieldsEmpty() {
        assertTrue(FileLinks.extract("就是聊聊天，没有文件").isEmpty())
    }

    // ---------- 真机翻车：打包结果 zip 的路径被 markdown 记号吞掉，卡片整个消失 ----------

    @Test
    fun extractsPathsWrappedInMarkdown() {
        // 最终回复里实际写的是 **`/sdcard/Download/WallOfInsanity_v1.34_il2cpp_dump.zip`** ——
        // 旧正则把尾部 ` 和 ** 一起吃进候选，扩展名校验失败 → 用户看不到任何文件卡片
        val text = "**`/sdcard/Download/WallOfInsanity_v1.34_il2cpp_dump.zip`** — 4.7MB（原 17.5MB，压缩率 73%）"
        assertEquals(
            listOf("/sdcard/Download/WallOfInsanity_v1.34_il2cpp_dump.zip"),
            FileLinks.extract(text),
        )
        // 行内代码风格（前后单反引号）
        assertEquals(
            listOf("/sdcard/Download/report.pdf"),
            FileLinks.extract("已生成 `/sdcard/Download/report.pdf`"),
        )
        // 表格单元格风格
        assertEquals(
            listOf("/sdcard/a/b.png"),
            FileLinks.extract("| 图 | /sdcard/a/b.png |"),
        )
    }

    @Test
    fun stripsAsciiPunctuationAroundPaths() {
        // "/sdcard/a.zip, and …" / 英文句号收尾：ASCII 标点也不许吞进候选
        assertEquals(
            listOf("/sdcard/a.zip", "/sdcard/b.zip"),
            FileLinks.extract("save to /sdcard/a.zip, then /sdcard/b.zip."),
        )
    }

    @Test
    fun extractsBareFileNamesButNotPathTails() {
        // 回复只提文件名（没写全路径）→ 裸名抽出来，用于对回真实路径
        assertEquals(
            listOf("WallOfInsanity.zip"),
            FileLinks.extractBareNames("打包完成：WallOfInsanity.zip（4.7MB，73% 压缩）"),
        )
        // 绝对路径里的文件名不算"裸名"（避免和 extract 重复出卡）
        assertTrue(FileLinks.extractBareNames("看 /sdcard/Download/abc.zip 里的内容").isEmpty())
        // 版本号不误伤
        assertTrue(FileLinks.extractBareNames("版本 v1.34 和 3.14 都不是文件").isEmpty())
    }

    @Test
    fun resolvesMentionsAgainstKnownPaths() {
        val known = listOf(
            "/sdcard/Download/old/WallOfInsanity.zip",
            "/sdcard/Download/WallOfInsanity.zip",
            "/sdcard/Download/README.md",
        )
        // 重名取最后出现的（通常是本轮最新产物）；顺序按文本出现顺序；忽略大小写
        assertEquals(
            listOf("/sdcard/Download/WallOfInsanity.zip"),
            FileLinks.resolveMentions("打包完成：wallofinsanity.zip", known),
        )
        assertEquals(
            listOf("/sdcard/Download/WallOfInsanity.zip", "/sdcard/Download/README.md"),
            FileLinks.resolveMentions("产物 WallOfInsanity.zip，说明见 README.md", known),
        )
        // 对不上就不给（绝不瞎猜路径）
        assertTrue(FileLinks.resolveMentions("打包完成：別的.zip", known).isEmpty())
        assertTrue(FileLinks.resolveMentions("打包完成：WallOfInsanity.zip", emptyList()).isEmpty())
    }

    // ---------- 真机反馈：APK / .so 这些以前弹不出来 ----------

    @Test
    fun extractsBuildArtifactsThatUsedToBeMissed() {
        // 用户实测：只有 .txt/.png 会弹卡片，编译产物弹不出来 —— 根因是扩展名白名单太窄
        val text = "产物：/sdcard/build/app-debug.apk、/sdcard/libs/libnative.so、" +
            "/sdcard/out/classes.dex、/data/local/tmp/frida-server.elf、/sdcard/out/app.aab"
        val got = FileLinks.extract(text)
        assertTrue("apk 要能抽出来", got.any { it.endsWith("app-debug.apk") })
        assertTrue("so 要能抽出来（以前漏的）", got.any { it.endsWith("libnative.so") })
        assertTrue("dex 要能抽出来", got.any { it.endsWith("classes.dex") })
        assertTrue("elf 要能抽出来", got.any { it.endsWith("frida-server.elf") })
        assertTrue("aab 要能抽出来", got.any { it.endsWith("app.aab") })
    }

    @Test
    fun classifiesKindsSoTheCardCanShowAnIcon() {
        assertEquals(FileLinks.Kind.APP, FileLinks.kindOf("/sdcard/x.apk"))
        assertEquals(FileLinks.Kind.BINARY, FileLinks.kindOf("/sdcard/x.so"))
        assertEquals(FileLinks.Kind.BINARY, FileLinks.kindOf("/sdcard/x.dex"))
        assertEquals(FileLinks.Kind.ARCHIVE, FileLinks.kindOf("/sdcard/x.zip"))
        assertEquals(FileLinks.Kind.CODE, FileLinks.kindOf("/sdcard/Main.kt"))
        assertEquals(FileLinks.Kind.IMAGE, FileLinks.kindOf("/sdcard/x.png"))
        assertEquals(FileLinks.Kind.OTHER, FileLinks.kindOf("/sdcard/x.unknownext"))
    }

    @Test
    fun givesEachKindItsOwnIcon() {
        assertEquals(Icons.Default.Android, FileLinks.iconFor("/sdcard/x.apk"))
        assertEquals(Icons.Default.Memory, FileLinks.iconFor("/sdcard/x.so"))
        assertEquals(Icons.Default.Archive, FileLinks.iconFor("/sdcard/x.zip"))
        assertEquals(Icons.Default.Code, FileLinks.iconFor("/sdcard/x.kt"))
    }

    // ---------- mime / 可否打开 ----------

    @Test
    fun apkGetsTheInstallMimeSoThePackageInstallerShowsUp() {
        assertEquals("application/vnd.android.package-archive", FileLinks.mimeOf("/sdcard/x.apk"))
    }

    @Test
    fun nativeLibsGetOctetStreamBecauseNoAppCanOpenThem() {
        assertEquals("application/octet-stream", FileLinks.mimeOf("/sdcard/libx.so"))
        assertTrue("二进制要能被识别为「多半打不开」", FileLinks.likelyUnopenable("/sdcard/libx.so"))
        assertTrue(FileLinks.likelyUnopenable("/sdcard/classes.dex"))
        assertFalse("apk 是有处理器的", FileLinks.likelyUnopenable("/sdcard/x.apk"))
        assertFalse("图片是有处理器的", FileLinks.likelyUnopenable("/sdcard/x.png"))
    }

    @Test
    fun codeAndConfigOpenAsPlainText() {
        assertEquals("text/plain", FileLinks.mimeOf("/sdcard/Main.kt"))
        assertEquals("text/plain", FileLinks.mimeOf("/sdcard/build.gradle"))
        assertEquals("text/plain", FileLinks.mimeOf("/sdcard/config.json"))
    }

    @Test
    fun sizeTextIsNullForMissingFiles() {
        // 不存在的文件不该给大小（也不该抛异常）
        assertEquals(null, FileLinks.sizeText("/sdcard/definitely-not-here-12345.bin"))
        assertFalse(FileLinks.exists("/sdcard/definitely-not-here-12345.bin"))
    }
}
