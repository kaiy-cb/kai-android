package com.mobileagent.agent

import com.mobileagent.data.repo.FileAttachment
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「引导」队列（Codex 式 steering）的语义：
 * - offer 挂上、drain 取走并清空（AgentLoop 每步开头取一次，取过的不会重复插入）；
 * - 没被取走的算数（RunCoordinator 收尾时会转成新的一轮，绝不吞消息）；
 * - clear 用于会话删除；普通停止会保留尚未消费的消息。
 */
class GuidanceQueueTest {

    @Test
    fun offerThenDrainReturnsAndClears() {
        val q = GuidanceQueue()
        q.offer(1L, "先别下载了", emptyList(), emptyList())
        assertTrue(q.hasPending(1L))
        val got = q.drain(1L)
        assertEquals(1, got.size)
        assertEquals("先别下载了", got[0].text)
        assertFalse("取过一次就不该再有", q.hasPending(1L))
        assertTrue(q.drain(1L).isEmpty())
    }

    @Test
    fun multipleGuidanceKeepsOrder() {
        val q = GuidanceQueue()
        q.offer(7L, "第一句", emptyList(), emptyList())
        q.offer(7L, "第二句", emptyList(), emptyList())
        assertEquals(listOf("第一句", "第二句"), q.drain(7L).map { it.text })
    }

    @Test
    fun clearDropsPending() {
        val q = GuidanceQueue()
        q.offer(2L, "算了", emptyList(), emptyList())
        q.clear(2L)
        assertFalse(q.hasPending(2L))
        assertTrue(q.drain(2L).isEmpty())
    }

    @Test
    fun conversationsAreIsolated() {
        val q = GuidanceQueue()
        q.offer(10L, "给 A 的话", emptyList(), emptyList())
        assertTrue(q.drain(11L).isEmpty())
        assertEquals("给 A 的话", q.drain(10L).single().text)
    }

    @Test
    fun durableGuidanceWaitsForTheStepBoundaryBeforeWritingHistory() = runBlocking {
        val q = GuidanceQueue()
        var writes = 0
        q.offer(1, "新的要求", emptyList(), emptyList(), persist = { writes++ })
        assertEquals(0, writes)
        val accepted = q.drain(1).single()
        assertEquals(0, writes)
        accepted.persist!!.invoke()
        assertEquals(1, writes)
        assertFalse(q.hasPending(1))
    }

    @Test(timeout = 10_000)
    fun concurrentOffersAndDrainsRetainEveryMessageExactlyOnce() = runBlocking {
        val q = GuidanceQueue()
        val writersDone = AtomicBoolean(false)
        val received = mutableListOf<String>()
        val reader = launch(Dispatchers.Default) {
            while (!writersDone.get()) {
                received += q.drain(1).map { it.text }
                yield()
            }
            received += q.drain(1).map { it.text }
        }
        try {
            coroutineScope {
                repeat(4) { writer ->
                    launch(Dispatchers.Default) {
                        repeat(1_000) { index ->
                            q.offer(1, "$writer:$index", emptyList(), emptyList())
                            if (index % 8 == 0) yield()
                        }
                    }
                }
            }
        } finally {
            writersDone.set(true)
        }
        reader.join()
        assertEquals(4_000, received.size)
        assertEquals(4_000, received.toSet().size)
        assertFalse(q.hasPending(1))
    }
}
