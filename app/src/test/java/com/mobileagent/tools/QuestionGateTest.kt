package com.mobileagent.tools

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuestionGateTest {
    private val options = listOf(QuestionGate.Option("A", ""))

    @Test
    fun lateAnswerForReplacedQuestionDoesNotAnswerTheCurrentOne() = runBlocking {
        val gate = QuestionGate()
        val old = async(start = CoroutineStart.UNDISPATCHED) {
            gate.ask("old", options, conversationId = 4)
        }
        val oldId = gate.pendingByConversation.value[4]!!.id
        val current = async(start = CoroutineStart.UNDISPATCHED) {
            gate.ask("current", options, conversationId = 4)
        }
        val currentId = gate.pendingByConversation.value[4]!!.id

        assertEquals("（上一个问题已被新问题取代）", old.await())
        assertFalse(gate.answer("stale", 4, oldId))
        assertEquals(currentId, gate.pendingByConversation.value[4]?.id)
        assertTrue(gate.answer("fresh", 4, currentId))
        assertEquals("fresh", current.await())
    }

    @Test
    fun cancellingOneSessionLeavesOtherQuestionAwaiting() = runBlocking {
        val gate = QuestionGate()
        val first = async(start = CoroutineStart.UNDISPATCHED) { gate.ask("one", options, 1) }
        val second = async(start = CoroutineStart.UNDISPATCHED) { gate.ask("two", options, 2) }
        val secondId = gate.pendingByConversation.value[2]!!.id

        gate.cancelAll(1)
        assertEquals("（任务已取消，用户未作答）", first.await())
        assertNotNull(gate.pendingByConversation.value[2])
        assertTrue(gate.answer("ok", 2, secondId))
        assertEquals("ok", second.await())
    }

    @Test
    fun cancelledQuestionCleanupPreservesAnImmediatelyStartedQuestion() = runBlocking {
        val gate = QuestionGate()
        val old = async(start = CoroutineStart.UNDISPATCHED) { gate.ask("old", options, 9) }
        gate.cancelAll(9)
        val current = async(start = CoroutineStart.UNDISPATCHED) { gate.ask("current", options, 9) }
        val currentId = gate.pendingByConversation.value[9]!!.id

        assertEquals("（任务已取消，用户未作答）", old.await())
        assertEquals(currentId, gate.pendingByConversation.value[9]?.id)
        assertTrue(gate.answer("fresh", 9, currentId))
        assertEquals("fresh", current.await())
    }
}
