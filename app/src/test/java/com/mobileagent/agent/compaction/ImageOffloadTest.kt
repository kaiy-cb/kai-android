package com.mobileagent.agent.compaction

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageOffloadTest {

    private fun refs(vararg pairs: Pair<Long, Int>) =
        pairs.map { (id, count) -> ImageOffload.MessageImageRef(id, count) }

    @Test
    fun `no offload when total images fit budget`() {
        val plan = ImageOffload.plan(refs(1L to 2, 2L to 1), maxImages = 10, keepLastMessages = 1)
        assertTrue(plan.isEmpty)
        assertEquals(0, plan.skippedImages)
        assertEquals(3, plan.keptImages)
        assertTrue(plan.targets.isEmpty())
    }

    @Test
    fun `last messages are protected and oldest images dropped first`() {
        // 消息 1/2/3 各有图；最近 1 条消息（3）受保护
        val plan = ImageOffload.plan(
            messages = refs(1L to 2, 2L to 2, 3L to 1),
            maxImages = 4,
            keepLastMessages = 1,
        )
        // 总 5 张，max 4 → 省略 1 张；最旧的是消息 1 的第 0 张
        assertEquals(1, plan.skippedImages)
        assertEquals(4, plan.keptImages)
        assertEquals(1, plan.targets.size)
        assertEquals(1L, plan.targets[0].messageId)
        assertEquals(listOf(0), plan.targets[0].imageIndexes)
    }

    @Test
    fun `zero budget keeps only protected latest messages`() {
        val plan = ImageOffload.plan(
            messages = refs(1L to 2, 2L to 2, 3L to 1),
            maxImages = 0,
            keepLastMessages = 1,
        )
        // 只保留消息 3 的 1 张；消息 1/2 的 4 张全部省略
        assertEquals(4, plan.skippedImages)
        assertEquals(1, plan.keptImages)
        assertEquals(listOf(1L, 2L), plan.targets.map { it.messageId })
        assertEquals(listOf(0, 1), plan.targets[0].imageIndexes)
        assertEquals(listOf(0, 1), plan.targets[1].imageIndexes)
    }

    @Test
    fun `single message drops its oldest indexes`() {
        val plan = ImageOffload.plan(
            messages = refs(9L to 3),
            maxImages = 2,
            keepLastMessages = 0,
        )
        assertEquals(1, plan.skippedImages)
        assertEquals(listOf(0), plan.targets[0].imageIndexes)
        assertEquals(9L, plan.targets[0].messageId)
    }

    @Test
    fun `empty messages plan is empty`() {
        val plan = ImageOffload.plan(emptyList(), maxImages = 5)
        assertTrue(plan.isEmpty)
        assertEquals(0, plan.keptImages)
    }

    @Test
    fun `negative keepLastMessages is treated as zero`() {
        val plan = ImageOffload.plan(
            messages = refs(1L to 2),
            maxImages = 1,
            keepLastMessages = -3,
        )
        assertEquals(1, plan.skippedImages)
        assertEquals(1, plan.keptImages)
    }
}
