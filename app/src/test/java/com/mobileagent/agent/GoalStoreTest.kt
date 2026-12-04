package com.mobileagent.agent

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * 目标文字覆盖（GoalStore）的持久化测试（2026-11-02）。
 *
 * 背景：目标条要显示"用户自己输入的提示词"；用户点「编辑」改的文字需要持久化，
 * 且新用户消息应作废旧覆盖（该逻辑在 ChatViewModel，文件层只保证读写/清理正确）。
 */
class GoalStoreTest {

    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("goal-store-test-").toFile()
    }

    @After
    fun tearDown() {
        runCatching { dir.deleteRecursively() }
    }

    @Test
    fun `save then load returns the edited goal`() {
        GoalStore.saveTo(dir, GoalRecord(conversationId = 7L, text = "开发 app", updatedAt = 123L))
        val loaded = GoalStore.loadFrom(dir, 7L)!!
        assertEquals(7L, loaded.conversationId)
        assertEquals("开发 app", loaded.text)
        assertEquals(123L, loaded.updatedAt)
        assertEquals(0, File(dir, "conv-7.json.tmp").let { if (it.exists()) 1 else 0 })
    }

    @Test
    fun `clear removes the override file`() {
        GoalStore.saveTo(dir, GoalRecord(conversationId = 8L, text = "旧目标", updatedAt = 1L))
        GoalStore.clearIn(dir, 8L)
        assertNull(GoalStore.loadFrom(dir, 8L))
    }

    @Test
    fun `missing or corrupt file returns null`() {
        assertNull(GoalStore.loadFrom(dir, 99L))
        File(dir, "conv-100.json").writeText("{not json")
        assertNull(GoalStore.loadFrom(dir, 100L))
    }
}
