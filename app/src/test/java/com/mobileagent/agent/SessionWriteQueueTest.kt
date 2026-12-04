package com.mobileagent.agent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionWriteQueueTest {
    @Test(timeout = 5_000)
    fun snapshotsPersistInOrderAndIdleWaitIncludesNewTail() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val writes = SessionWriteQueue(scope)
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        val third = CompletableDeferred<Unit>()
        val persisted = mutableListOf<String>()
        var otherSessionFinished = false
        try {
            writes.submit(1) { first.await(); persisted += "old snapshot" }
            writes.submit(1) { second.await(); persisted += "new snapshot" }
            writes.submit(2) { otherSessionFinished = true }
            assertTrue("Independent conversations must not wait for each other's storage", otherSessionFinished)
            writes.awaitIdle(2)
            val idle = async(start = CoroutineStart.UNDISPATCHED) { writes.awaitIdle(1) }
            assertFalse(idle.isCompleted)
            assertTrue(persisted.isEmpty())

            first.complete(Unit)
            assertEquals(listOf("old snapshot"), persisted)
            assertFalse(idle.isCompleted)
            writes.submit(1) { third.await(); persisted += "final snapshot" }
            second.complete(Unit)
            yield()
            assertEquals(listOf("old snapshot", "new snapshot"), persisted)
            assertFalse("awaitIdle must follow writes added while it was waiting", idle.isCompleted)
            third.complete(Unit)
            idle.await()
            assertEquals(listOf("old snapshot", "new snapshot", "final snapshot"), persisted)
        } finally {
            first.complete(Unit)
            second.complete(Unit)
            third.complete(Unit)
            scope.cancel()
        }
    }

    @Test(timeout = 5_000)
    fun failedSnapshotDoesNotPreventTheNextSnapshotFromPersisting() = runBlocking {
        val failures = mutableListOf<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined + CoroutineExceptionHandler { _, error -> failures += error })
        val writes = SessionWriteQueue(scope)
        val releaseFirst = CompletableDeferred<Unit>()
        var saved = false
        try {
            writes.submit(1) { releaseFirst.await(); error("storage temporarily unavailable") }
            writes.submit(1) { saved = true }
            assertFalse(saved)
            releaseFirst.complete(Unit)
            writes.awaitIdle(1)
            assertTrue(saved)
            assertEquals(1, failures.size)
        } finally {
            releaseFirst.complete(Unit)
            scope.cancel()
        }
    }
}
