package com.mobileagent.data.repo

import com.mobileagent.data.db.MessageEntity
import com.mobileagent.data.db.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 历史窗口按**预算**挑，不再按"最近 60 条"。
 *
 * 真机问题：长任务跑到中段，60 条窗口把"用户最初要什么"静默丢掉，
 * 模型自己也不知道为什么忘了——这里锁住"永远优先保留最近的内容，且不超预算"。
 */
class HistoryWindowTest {

    private fun msg(id: Long, text: String): MessageEntity = MessageEntity(
        id = id,
        conversationId = 1L,
        role = MessageRole.USER,
        content = text,
        createdAt = id,
    )

    @Test
    fun keepsEverythingWhenItFits() {
        val all = listOf(msg(1, "短"), msg(2, "也很短"))
        assertEquals(all, HistoryWindow.pickWithinBudget(all, contextWindow = 128_000))
    }

    @Test
    fun keepsTheNewestWhenOverBudget() {
        // 每条 1000 个汉字 ≈ 1000 token，窗口 10k → 预算 5500 token ≈ 5 条多一点
        val all = (1..20).map { msg(it.toLong(), "字".repeat(1000)) }
        val kept = HistoryWindow.pickWithinBudget(all, contextWindow = 10_000)
        assertTrue("必须真的裁剪：${kept.size}", kept.size < all.size)
        assertEquals("保留的必须是最近的一段（顺序不变）", all.takeLast(kept.size), kept)
        assertTrue("最新的那条一定要在", kept.last().id == 20L)
    }

    @Test
    fun neverReturnsEmptyForTinyWindow() {
        // 预算再小也必须留一条：返回空列表 = 模型彻底看不到上下文（比超一点预算糟得多）。
        // 单条本身就超预算时由 toLlmMessages 按预算截断内容，而不是整条丢掉。
        val all = listOf(msg(1, "字".repeat(50_000)), msg(2, "字".repeat(50_000)))
        val kept = HistoryWindow.pickWithinBudget(all, contextWindow = 100)
        assertEquals("至少保留最新那一条", 1, kept.size)
        assertEquals(2L, kept.first().id)
    }

    @Test
    fun tinyWindowStillYieldsUsableCharBudget() {
        assertTrue("字符预算必须为正，否则截断会出错", HistoryWindow.budgetChars(100) > 0)
        assertTrue(HistoryWindow.budgetChars(128_000) > HistoryWindow.budgetChars(8_000))
    }

    @Test
    fun unlimitedWindowKeepsEverything() {
        val all = (1..80).map { msg(it.toLong(), "x".repeat(500)) }
        assertEquals(all, HistoryWindow.pickWithinBudget(all, contextWindow = 0))
    }

    @Test
    fun emptyHistoryIsHandled() {
        assertTrue(HistoryWindow.pickWithinBudget(emptyList(), contextWindow = 8_000).isEmpty())
    }

    @Test
    fun biggerWindowKeepsAtLeastAsMuch() {
        val all = (1..50).map { msg(it.toLong(), "字".repeat(200)) }
        val small = HistoryWindow.pickWithinBudget(all, contextWindow = 8_000)
        val large = HistoryWindow.pickWithinBudget(all, contextWindow = 64_000)
        assertTrue("窗口越大保留越多：${small.size} vs ${large.size}", large.size >= small.size)
    }
}
