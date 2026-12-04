package com.mobileagent.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercises the production handoff and write queue; real Room rollback is tested separately. */
class DurableQueueHandoffTest {
    private data class Request(val text: String)

    private class Fixture {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val writes = SessionWriteQueue(scope)
        val lock = Any()
        val visible = HashMap<Long, List<Request>>()
        val diskQueue = HashMap<Long, List<Request>>()
        val history = HashMap<Long, MutableList<Request>>()
        var beforeAccept: suspend (Long) -> Unit = {}
        private var nextMessageId = 1L
        val handoff = DurableQueueHandoff(
            writes, lock,
            visibleQueue = { visible[it].orEmpty() },
            saveQueue = { id, items -> diskQueue[id] = items.toList() },
            accept = { id, item, remaining ->
                beforeAccept(id)
                history.getOrPut(id) { mutableListOf() }.add(item)
                diskQueue[id] = remaining.toList()
                nextMessageId++
            },
        )

        fun enqueue(id: Long, item: Request) = synchronized(lock) {
            visible[id] = visible[id].orEmpty() + item
            handoff.persist(id)
        }

        fun select(id: Long, index: Int = 0): DurableQueueHandoff.Lease<Request> = synchronized(lock) {
            val item = visible.getValue(id)[index]
            val lease = handoff.reserve(id, item)
            visible[id] = visible.getValue(id).filterIndexed { i, _ -> i != index }
            handoff.persist(id)
            lease
        }

        fun restore(id: Long, except: Request? = null) = synchronized(lock) {
            visible[id] = handoff.releaseUncommitted(id, except) + visible[id].orEmpty()
            handoff.persist(id)
        }
    }

    @Test(timeout = 5_000)
    fun hiddenGuidanceRemainsRecoverableUntilItsAtomicAcceptance() = runBlocking {
        val f = Fixture()
        try {
            val guidance = Request("change the plan")
            f.enqueue(1, guidance)
            val lease = f.select(1)
            assertTrue(f.visible.getValue(1).isEmpty())
            assertEquals(listOf(guidance), f.diskQueue[1])
            assertTrue(f.history.isEmpty())
            // A restart at this point can restore the source from disk.
            val recovered = f.diskQueue.getValue(1).toList()
            assertEquals(listOf(guidance), recovered)
            f.handoff.commit(1, lease)
            assertEquals(listOf(guidance), f.history[1])
            assertTrue(f.diskQueue.getValue(1).isEmpty())
            f.restore(1)
            assertTrue("Already accepted guidance must not be requeued on stop", f.visible.getValue(1).isEmpty())
        } finally {
            f.scope.cancel()
        }
    }

    @Test(timeout = 5_000)
    fun snapshotsScheduledAroundCommitCannotResurrectItsSource() = runBlocking {
        val f = Fixture()
        val release = CompletableDeferred<Unit>()
        try {
            val source = Request("guided")
            f.enqueue(1, source)
            val lease = f.select(1)
            f.writes.submit(1) { release.await() }
            f.handoff.persist(1) // queued before transfer
            val accepting = async(start = CoroutineStart.UNDISPATCHED) { f.handoff.commit(1, lease) }
            val later = Request("later request")
            f.enqueue(1, later) // queued after transfer, while source is still held
            release.complete(Unit)
            accepting.await()
            f.writes.awaitIdle(1)
            assertEquals(listOf(source), f.history[1])
            assertEquals(listOf(later), f.diskQueue[1])
        } finally {
            release.complete(Unit)
            f.scope.cancel()
        }
    }

    @Test(timeout = 5_000)
    fun messagesEnqueuedDuringTheTransactionSurviveItsAck() = runBlocking {
        val f = Fixture()
        val release = CompletableDeferred<Unit>()
        try {
            val source = Request("guided")
            val later = Request("arrived during storage write")
            f.enqueue(1, source)
            val lease = f.select(1)
            f.beforeAccept = { release.await() }
            val accepting = async(start = CoroutineStart.UNDISPATCHED) { f.handoff.commit(1, lease) }
            f.enqueue(1, later)
            assertEquals(listOf(source), f.diskQueue[1])
            release.complete(Unit)
            accepting.await()
            f.writes.awaitIdle(1)
            assertEquals(listOf(source), f.history[1])
            assertEquals(listOf(later), f.diskQueue[1])
        } finally {
            release.complete(Unit)
            f.scope.cancel()
        }
    }

    @Test(timeout = 5_000)
    fun failedTransferRemainsRecoverableAcrossLaterSnapshotWrites() = runBlocking {
        val f = Fixture()
        try {
            val source = Request("do not lose this")
            val later = Request("next")
            f.enqueue(1, source)
            val lease = f.select(1)
            f.beforeAccept = { error("transaction failed") }
            assertTrue(runCatching { f.handoff.commit(1, lease) }.isFailure)
            f.enqueue(1, later)
            f.writes.awaitIdle(1)
            assertTrue(f.history.isEmpty())
            assertEquals(listOf(source, later), f.diskQueue[1])
            assertTrue(f.handoff.takeFailure(1))
            f.restore(1)
            assertEquals(listOf(source, later), f.visible[1])
            assertEquals(listOf(source, later), f.diskQueue[1])
        } finally {
            f.scope.cancel()
        }
    }

    @Test(timeout = 5_000)
    fun cancellingTheConsumerWaitsForCommitAndDoesNotDuplicateOnRetry() = runBlocking {
        val f = Fixture()
        val release = CompletableDeferred<Unit>()
        try {
            val source = Request("accepted once")
            f.enqueue(1, source)
            val lease = f.select(1)
            f.beforeAccept = { release.await() }
            val accepting = async(start = CoroutineStart.UNDISPATCHED) { f.handoff.commit(1, lease) }
            accepting.cancel()
            yield()
            assertFalse(accepting.isCompleted)
            assertEquals(listOf(source), f.diskQueue[1])
            release.complete(Unit)
            accepting.cancelAndJoin()
            f.handoff.commit(1, lease)
            assertEquals(listOf(source), f.history[1])
            f.restore(1)
            assertTrue(f.diskQueue.getValue(1).isEmpty())
        } finally {
            release.complete(Unit)
            f.scope.cancel()
        }
    }

    @Test(timeout = 5_000)
    fun identicalTextIsTwoRequestsWhileRetryOfOneLeaseIsOneMessage() = runBlocking {
        val f = Fixture()
        try {
            val first = Request("same text")
            val second = Request("same text")
            f.enqueue(1, first)
            f.enqueue(1, second)
            val firstLease = f.select(1)
            val secondLease = f.select(1)
            val firstId = f.handoff.commit(1, firstLease)
            assertEquals(firstId, f.handoff.commit(1, firstLease))
            f.handoff.commit(1, secondLease)
            assertEquals(listOf(first, second), f.history[1])
            assertTrue(f.diskQueue.getValue(1).isEmpty())
        } finally {
            f.scope.cancel()
        }
    }

    @Test(timeout = 5_000)
    fun stoppingReturnsUnacceptedGuidanceButKeepsImmediateSendReserved() = runBlocking {
        val f = Fixture()
        try {
            val guidance = Request("guided")
            val immediate = Request("send now")
            f.enqueue(1, guidance)
            f.enqueue(1, immediate)
            f.select(1)
            val immediateLease = f.select(1)
            f.restore(1, except = immediate)
            assertEquals(listOf(guidance), f.visible[1])
            f.handoff.commit(1, immediateLease)
            assertEquals(listOf(immediate), f.history[1])
            assertEquals(listOf(guidance), f.diskQueue[1])
        } finally {
            f.scope.cancel()
        }
    }

    @Test(timeout = 5_000)
    fun oneSessionsTransferDoesNotBlockAnotherSession(): Unit = runBlocking {
        val f = Fixture()
        val release = CompletableDeferred<Unit>()
        try {
            val first = Request("first session")
            val second = Request("second session")
            f.enqueue(1, first)
            f.enqueue(2, second)
            val a = f.select(1)
            val b = f.select(2)
            f.beforeAccept = { if (it == 1L) release.await() }
            val firstCommit = async(start = CoroutineStart.UNDISPATCHED) { f.handoff.commit(1, a) }
            f.handoff.commit(2, b)
            assertEquals(listOf(second), f.history[2])
            assertFalse(firstCommit.isCompleted)
            release.complete(Unit)
            firstCommit.await()
        } finally {
            release.complete(Unit)
            f.scope.cancel()
        }
    }
}
