package com.mobileagent.tools

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovalGateTest {

    @Test
    fun replacementAndOldWaiterCleanupPreserveTheNewRequest() = runBlocking {
        val gate = ApprovalGate()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            gate.requestApproval("write_file", "old", "test", conversationId = 10)
        }
        val firstId = gate.pendingByConversation.value[10]!!.id
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            gate.requestApproval("write_file", "new", "test", conversationId = 10)
        }
        val secondId = gate.pendingByConversation.value[10]!!.id

        assertFalse(first.await())
        assertEquals(secondId, gate.pendingByConversation.value[10]?.id)
        assertFalse(gate.approve(10, firstId))
        assertTrue(gate.approve(10, secondId))
        assertTrue(second.await())
        assertNull(gate.pendingByConversation.value[10])
    }

    @Test
    fun cancellationIsScopedToOneConversation() = runBlocking {
        val gate = ApprovalGate()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            gate.requestApproval("write_file", "one", "test", conversationId = 11)
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            gate.requestApproval("run_shell", "two", "test", conversationId = 22)
        }
        val secondId = gate.pendingByConversation.value[22]!!.id

        gate.cancelAll(11)
        assertFalse(first.await())
        assertNull(gate.pendingByConversation.value[11])
        assertNotNull(gate.pendingByConversation.value[22])
        assertTrue(gate.approve(22, secondId))
        assertTrue(second.await())
    }

    @Test
    fun rememberCallbackForStaleRequestCannotApproveReplacement() = runBlocking {
        val gate = ApprovalGate()
        var remembered = false
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            gate.requestApproval(
                "write_file", "old", "test", conversationId = 33,
                onRemember = { remembered = true },
            )
        }
        val firstId = gate.pendingByConversation.value[33]!!.id
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            gate.requestApproval("write_file", "new", "test", conversationId = 33)
        }
        assertFalse(first.await())

        assertFalse(gate.approveAndRemember(33, firstId))
        assertFalse(remembered)
        val secondId = gate.pendingByConversation.value[33]!!.id
        assertTrue(gate.approve(33, secondId))
        assertTrue(second.await())
    }

    @Test
    fun cancelledWaiterCleanupDoesNotRemoveAnImmediatelyStartedRequest() = runBlocking {
        val gate = ApprovalGate()
        val old = async(start = CoroutineStart.UNDISPATCHED) {
            gate.requestApproval("run_shell", "old", "test", conversationId = 40)
        }
        gate.cancelAll(40)
        val current = async(start = CoroutineStart.UNDISPATCHED) {
            gate.requestApproval("run_shell", "current", "test", conversationId = 40)
        }
        val currentId = gate.pendingByConversation.value[40]!!.id

        assertFalse(old.await())
        assertEquals(currentId, gate.pendingByConversation.value[40]?.id)
        assertTrue(gate.approve(40, currentId))
        assertTrue(current.await())
    }

    @Test
    fun replacementDuringRememberCallbackIsNotApprovedByTheOldAction() = runBlocking {
        val gate = ApprovalGate()
        val finishRemember = CompletableDeferred<Unit>()
        val old = async(start = CoroutineStart.UNDISPATCHED) {
            gate.requestApproval("run_shell", "old", "test", conversationId = 50,
                onRemember = { finishRemember.await() })
        }
        val oldId = gate.pendingByConversation.value[50]!!.id
        val remember = async(start = CoroutineStart.UNDISPATCHED) { gate.approveAndRemember(50, oldId) }
        val current = async(start = CoroutineStart.UNDISPATCHED) {
            gate.requestApproval("run_shell", "current", "test", conversationId = 50)
        }
        val currentId = gate.pendingByConversation.value[50]!!.id

        assertFalse(old.await())
        finishRemember.complete(Unit)
        assertFalse(remember.await())
        assertFalse(current.isCompleted)
        assertTrue(gate.reject(50, currentId))
        assertFalse(current.await())
    }

    @Test
    fun failedRememberWriteLeavesApprovalPending() = runBlocking {
        val gate = ApprovalGate()
        val approval = async(start = CoroutineStart.UNDISPATCHED) {
            gate.requestApproval("run_shell", "pending", "test", conversationId = 60,
                onRemember = { throw java.io.IOException("disk full") })
        }
        val id = gate.pendingByConversation.value[60]!!.id

        assertFalse(gate.approveAndRemember(60, id))
        assertFalse(approval.isCompleted)
        assertEquals(id, gate.pendingByConversation.value[60]?.id)
        assertTrue(gate.approve(60, id))
        assertTrue(approval.await())
    }

    @Test
    fun waitTimesAndResetsRemainIsolatedAcrossConversations() = runBlocking {
        var clockMs = 0L
        val gate = ApprovalGate { clockMs * 1_000_000L }
        gate.resetWait(10)
        gate.resetWait(20)
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            gate.requestApproval("run_shell", "one", "test", conversationId = 10)
        }
        clockMs = 7L
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            gate.requestApproval("run_shell", "two", "test", conversationId = 20)
        }

        clockMs = 20L
        assertTrue(gate.approve(10))
        assertTrue(first.await())
        assertEquals(20L, gate.lastWaitMs(10))
        assertEquals(0L, gate.lastWaitMs(20))
        gate.resetWait(10)

        clockMs = 32L
        assertTrue(gate.approve(20))
        assertTrue(second.await())
        assertEquals(0L, gate.lastWaitMs(10))
        assertEquals(25L, gate.lastWaitMs(20))
    }

    @Test
    fun multipleApprovalsWithinOneToolAccumulateUntilReset() = runBlocking {
        var clockMs = 0L
        val gate = ApprovalGate { clockMs * 1_000_000L }
        gate.resetWait(30)
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            gate.requestApproval("run_shell", "one", "test", conversationId = 30)
        }
        clockMs = 15L
        assertTrue(gate.approve(30))
        assertTrue(first.await())
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            gate.requestApproval("run_shell", "two", "test", conversationId = 30)
        }
        clockMs = 22L
        assertTrue(gate.approve(30))
        assertTrue(second.await())

        assertEquals(22L, gate.lastWaitMs(30))
        gate.resetWait(30)
        assertEquals(0L, gate.lastWaitMs(30))
    }

    @Test
    fun cancelledWaiterCannotAddTimeToANewToolAfterReset() = runBlocking {
        var clockMs = 0L
        val gate = ApprovalGate { clockMs * 1_000_000L }
        gate.resetWait(40)
        val old = async(start = CoroutineStart.UNDISPATCHED) {
            gate.requestApproval("run_shell", "old", "test", conversationId = 40)
        }
        clockMs = 10L
        gate.cancelAll(40)
        gate.resetWait(40)
        val current = async(start = CoroutineStart.UNDISPATCHED) {
            gate.requestApproval("run_shell", "current", "test", conversationId = 40)
        }

        clockMs = 20L
        assertFalse(old.await())
        assertEquals(0L, gate.lastWaitMs(40))
        clockMs = 40L
        assertTrue(gate.approve(40))
        assertTrue(current.await())
        assertEquals(30L, gate.lastWaitMs(40))
    }

    // ---------- 拒绝附言（用户说清"为什么拒绝"，模型按它换方案） ----------

    @Test
    fun rejectWithNoteDeliversNoteThenClearsIt() = runBlocking {
        val gate = ApprovalGate()
        val decision = async(start = CoroutineStart.UNDISPATCHED) {
            gate.requestApproval("run_shell", "rm -rf /sdcard/xxx", "危险命令", conversationId = 70)
        }
        assertTrue(gate.rejectWithNote("会删数据，改用只读方式", conversationId = 70))
        assertFalse(decision.await())
        assertEquals("会删数据，改用只读方式", gate.consumeRejectNote(70))
        // 取走即清：不能串到下一次审批
        assertNull(gate.consumeRejectNote(70))
    }

    @Test
    fun staleNoteIsClearedWhenNextApprovalStarts() = runBlocking {
        val gate = ApprovalGate()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            gate.requestApproval("run_shell", "a", "r", conversationId = 71)
        }
        gate.rejectWithNote("第一次的说明", conversationId = 71)
        first.await()
        assertEquals("第一次的说明", gate.consumeRejectNote(71))

        // 人为制造残留，确认下一次审批开始时会被清掉
        gate.rejectWithNote("残留", conversationId = 71)
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            gate.requestApproval("run_shell", "b", "r", conversationId = 71)
        }
        gate.reject(71)
        second.await()
        assertNull(gate.consumeRejectNote(71))
    }

    @Test
    fun rejectWithoutNoteKeepsLegacyBehaviour() = runBlocking {
        val gate = ApprovalGate()
        val decision = async(start = CoroutineStart.UNDISPATCHED) {
            gate.requestApproval("write_file", "x", "r", conversationId = 72)
        }
        assertTrue(gate.reject(72))
        assertFalse(decision.await())
        assertNull(gate.consumeRejectNote(72))
    }

    @Test
    fun approvedDecisionHasNoNote() = runBlocking {
        val gate = ApprovalGate()
        val decision = async(start = CoroutineStart.UNDISPATCHED) {
            gate.requestApproval("tap", "x", "r", conversationId = 73)
        }
        assertTrue(gate.approve(73))
        assertTrue(decision.await())
        assertNull(gate.consumeRejectNote(73))
    }
}
