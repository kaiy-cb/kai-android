package com.mobileagent.experience

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 快捷路径清单：标题取第一行有内容的文本、空文件不崩、没有清单时不注入、
 * 注入清单只给"App + 一行说明 + 路径"（正文让模型真要用时自己读）。
 */
class ShortcutStoreTest {

    private fun tempDir(): java.io.File =
        java.nio.file.Files.createTempDirectory("shortcuts").toFile()

    @Test
    fun listsMdFilesWithTitleFromFirstContentLine() {
        val dir = tempDir()
        try {
            dir.resolve("淘宝.md").writeText("# 下单固定流程\n\n## 前置条件\n在商品详情页\n")
            dir.resolve("微信.md").writeText("给指定联系人发消息\n\n步骤……\n")
            dir.resolve("readme.txt").writeText("不是 md，忽略")
            val store = ShortcutStore.inDirectory(dir)
            val items = store.list()
            assertEquals(2, items.size)
            val taobao = items.first { it.app == "淘宝" }
            assertEquals("下单固定流程", taobao.title)
            assertEquals(dir.resolve("淘宝.md").absolutePath, taobao.path)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun emptyFileFallsBackToGenericTitle() {
        val dir = tempDir()
        try {
            dir.resolve("支付宝.md").writeText("")
            val store = ShortcutStore.inDirectory(dir)
            assertEquals("支付宝 的操作步骤", store.list()[0].title)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun emptyDirectoryRendersNullAndDoesNotCrash() {
        val dir = tempDir()
        try {
            val store = ShortcutStore.inDirectory(dir)
            assertTrue(store.list().isEmpty())
            assertNull("没有快捷路径时不注入", store.render())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun missingDirectoryIsTreatedAsEmpty() {
        val dir = java.io.File(tempDir(), "not-created")
        val store = ShortcutStore.inDirectory(dir)
        assertTrue(store.list().isEmpty())
        assertNull(store.render())
    }

    @Test
    fun renderListsPathAndCapsLongLists() {
        val dir = tempDir()
        try {
            repeat(12) { i ->
                dir.resolve("app$i.md").writeText("说明 $i\n")
            }
            val store = ShortcutStore.inDirectory(dir)
            val rendered = store.render()!!
            assertTrue(rendered.contains("## 快捷路径"))
            assertTrue(rendered.contains("read_file "))
            // 最多列 MAX_FILES 个：注入是有预算的，不能把每次请求撑大
            assertTrue(rendered.lines().count { it.startsWith("- ") } <= ShortcutStore.MAX_FILES)
            assertTrue("提醒模型先校验前置条件", rendered.contains("先校验它写的前置条件"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
