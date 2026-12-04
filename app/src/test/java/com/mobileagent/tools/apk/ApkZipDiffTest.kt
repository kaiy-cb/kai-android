package com.mobileagent.tools.apk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** APK 版本对比（迭代分析：新版加了什么 so/资源/权限类文件）。 */
class ApkZipDiffTest {

    private fun e(name: String, size: Long, crc: Long = size) = ApkEntry(name, size, size / 2, crc)

    @Test
    fun `detects added removed and changed entries`() {
        val old = listOf(e("classes.dex", 100), e("lib/arm64-v8a/liba.so", 200), e("old.txt", 10))
        val new = listOf(e("classes.dex", 150), e("lib/arm64-v8a/liba.so", 200), e("new.txt", 5))
        val diff = ApkZipDiff.compare(old, new)
        assertEquals(listOf("new.txt"), diff.added.map { it.name })
        assertEquals(listOf("old.txt"), diff.removed.map { it.name })
        assertEquals(listOf("classes.dex"), diff.changed.map { it.name })
        assertEquals(1, diff.sameCount)
        assertEquals(3, diff.totalChanges)
    }

    @Test
    fun `identical apks report no changes`() {
        val list = listOf(e("a", 1), e("b", 2))
        val diff = ApkZipDiff.compare(list, list)
        assertEquals(0, diff.totalChanges)
        assertTrue(diff.summary().contains("完全一致"))
    }

    @Test
    fun `summary lists directions with names`() {
        val diff = ApkZipDiff.compare(emptyList(), listOf(e("classes2.dex", 42)))
        val text = diff.summary()
        assertTrue(text.contains("新增 1"))
        assertTrue(text.contains("+ classes2.dex"))
    }
}
