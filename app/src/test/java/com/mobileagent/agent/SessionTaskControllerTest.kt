package com.mobileagent.agent

import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real coroutine lifecycles, with dispatch/acquire/cleanup barriers for the race windows. */
class SessionTaskControllerTest {
    private class ManualDispatcher : CoroutineDispatcher() {
        private val pending = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            pending.addLast(block)
        }

        fun runCurrent() {
            var steps = 0
            while (pending.isNotEmpty()) {
                check(++steps < 10_000) { "Coroutine dispatch did not settle" }
                pending.removeFirst().run()
            }
        }
    }

    @Test(timeout = 5_000)
    fun reservationCoversDispatchSlotWaitAndCleanup() = runBlocking {
        val dispatcher = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val controller = SessionTaskController(scope)
        val slot = Semaphore(1, acquiredPermits = 1)
        val releaseCleanup = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        fun tryDuplicate() = controller.start(1, work = { events += "duplicate" }, cleanup = {}, onFinished = { _, _ -> })
        try {
            assertTrue(controller.start(1, onReserved = { events += "reserved" }, work = {
                events += "waiting"
                slot.acquire()
                events += "worked"
            }, cleanup = {
                events += "cleanup"
                releaseCleanup.await()
                slot.release()
            }, onFinished = { outcome, allowed ->
                assertFalse(outcome.cancelled)
                assertTrue(allowed)
                events += "finished"
            }))
            assertEquals(listOf("reserved"), events)
            assertTrue(controller.isBusy(1))
            assertFalse(tryDuplicate())

            dispatcher.runCurrent()
            assertEquals(listOf("reserved", "waiting"), events)
            assertTrue(controller.isBusy(1))
            assertFalse(tryDuplicate())

            slot.release()
            dispatcher.runCurrent()
            assertEquals(listOf("reserved", "waiting", "worked", "cleanup"), events)
            assertTrue(controller.isBusy(1))
            assertFalse(tryDuplicate())

            releaseCleanup.complete(Unit)
            dispatcher.runCurrent()
            assertEquals(listOf("reserved", "waiting", "worked", "cleanup", "finished"), events)
            assertFalse(controller.hasTasks())
        } finally {
            releaseCleanup.complete(Unit)
            scope.cancel()
            dispatcher.runCurrent()
        }
    }

    @Test(timeout = 5_000)
    fun cancellingBeforeFirstDispatchStillCleansAndFinishesExactlyOnce() {
        val dispatcher = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val controller = SessionTaskController(scope)
        var workCalls = 0
        var cleanupCalls = 0
        var finishedCalls = 0
        try {
            assertTrue(controller.start(1, work = { workCalls++ }, cleanup = { outcome ->
                assertTrue(outcome.cancelled)
                cleanupCalls++
            }, onFinished = { outcome, _ ->
                assertTrue(outcome.cancelled)
                finishedCalls++
            }))
            assertTrue(controller.cancel(1))
            assertTrue(controller.isBusy(1))
            dispatcher.runCurrent()
            assertEquals(0, workCalls)
            assertEquals(1, cleanupCalls)
            assertEquals(1, finishedCalls)
            assertFalse(controller.isBusy(1))
            assertFalse(controller.cancel(1))
        } finally {
            scope.cancel()
            dispatcher.runCurrent()
        }
    }

    @Test(timeout = 5_000)
    fun stopAndJoinWaitsForCleanupAndFinalWriteWithoutLettingReplacementEscape() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val controller = SessionTaskController(scope)
        val releaseCleanup = CompletableDeferred<Unit>()
        val releaseFlush = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        try {
            controller.start(1, work = { awaitCancellation() }, cleanup = {
                events += "cleanup"
                releaseCleanup.await()
            }, onFinished = { outcome, allowed ->
                assertTrue(outcome.cancelled)
                assertFalse(allowed)
                assertFalse(controller.start(1, work = {}, cleanup = {}, onFinished = { _, _ -> }))
                events += "finished"
            })
            val stopped = async(start = CoroutineStart.UNDISPATCHED) {
                controller.cancelAndJoin(1, afterCancel = { events += "gates closed" }, afterStopped = {
                    events += "flush"
                    releaseFlush.await()
                })
                events += "returned"
            }
            assertTrue(controller.isBusy(1))
            assertTrue(controller.isHeld(1))
            assertFalse(stopped.isCompleted)
            assertFalse(controller.start(1, work = {}, cleanup = {}, onFinished = { _, _ -> }))

            releaseCleanup.complete(Unit)
            // The stop coroutine resumes on runBlocking's dispatcher.
            kotlinx.coroutines.yield()
            assertTrue(events.contains("flush"))
            assertFalse(controller.isBusy(1))
            assertTrue(controller.isHeld(1))
            assertFalse(stopped.isCompleted)
            assertFalse(controller.start(1, work = {}, cleanup = {}, onFinished = { _, _ -> }))

            releaseFlush.complete(Unit)
            stopped.await()
            assertEquals(listOf("cleanup", "gates closed", "finished", "flush", "returned"), events)
            assertFalse(controller.isHeld(1))
        } finally {
            releaseCleanup.complete(Unit)
            releaseFlush.complete(Unit)
            scope.cancel()
        }
    }

    @Test(timeout = 5_000)
    fun immediateReplacementStartsOnceAfterOldGatesAreClosed() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val controller = SessionTaskController(scope)
        var gatesClosed = false
        var replacementRuns = 0
        var originalCompletions = 0
        try {
            controller.start(1, work = { awaitCancellation() }, cleanup = {}, onFinished = { outcome, allowed ->
                originalCompletions++
                assertTrue(outcome.cancelled)
                assertTrue(allowed)
                assertTrue(controller.start(1, work = {
                    assertTrue("Old gate cancellation must not reach the replacement", gatesClosed)
                    replacementRuns++
                    awaitCancellation()
                }, cleanup = {}, onFinished = { _, _ -> }))
            })
            assertTrue(controller.cancel(1) { gatesClosed = true })
            assertEquals(1, originalCompletions)
            assertEquals(1, replacementRuns)
            assertTrue(controller.isBusy(1))
            controller.cancelAndJoin(1)
            assertFalse(controller.hasTasks())
            assertEquals(1, replacementRuns)
        } finally {
            scope.cancel()
        }
    }

    @Test(timeout = 5_000)
    fun stoppingOneSessionDoesNotCancelAnother() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val controller = SessionTaskController(scope)
        val firstCleanup = CompletableDeferred<Unit>()
        val finished = mutableListOf<Long>()
        try {
            controller.start(1, work = { awaitCancellation() }, cleanup = { firstCleanup.await() }, onFinished = { _, _ -> finished += 1L })
            controller.start(2, work = { awaitCancellation() }, cleanup = {}, onFinished = { _, _ -> finished += 2L })
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { controller.cancelAndJoin(1) }
            assertTrue(controller.isBusy(1))
            assertTrue(controller.isBusy(2))
            assertTrue(finished.isEmpty())
            firstCleanup.complete(Unit)
            stopping.await()
            assertEquals(listOf(1L), finished)
            assertTrue(controller.isBusy(2))
            controller.cancelAndJoin(2)
            assertEquals(listOf(1L, 2L), finished)
        } finally {
            firstCleanup.complete(Unit)
            scope.cancel()
        }
    }

    @Test(timeout = 5_000)
    fun workerFailureStillCleansAndReleasesReservation() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val controller = SessionTaskController(scope)
        val failure = IllegalStateException("failed worker")
        var cleaned = false
        var reported: SessionTaskController.Outcome? = null
        try {
            controller.start(1, work = { throw failure }, cleanup = { cleaned = true }, onFinished = { outcome, _ -> reported = outcome })
            assertTrue(cleaned)
            assertFalse(controller.hasTasks())
            assertSame(failure, reported?.failure)
            assertFalse(reported!!.cancelled)
        } finally {
            scope.cancel()
        }
    }

    @Test(timeout = 5_000)
    fun forceReleaseUnsticksWorkerThatNeverReturns() = runBlocking {
        val dispatcher = ManualDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val controller = SessionTaskController(scope)
        val outcomes = mutableListOf<SessionTaskController.Outcome>()
        assertTrue(
            controller.start(
                7,
                work = { awaitCancellation() },
                cleanup = {},
                onFinished = { outcome, _ -> outcomes += outcome },
            ),
        )
        dispatcher.runCurrent()
        assertTrue(controller.isBusy(7))

        // 模拟卡死：worker 永不返回，强制释放后 UI/队列必须立刻恢复。
        assertTrue(controller.forceRelease(7))
        assertFalse("forceRelease 后必须不再 busy", controller.isBusy(7))
        assertEquals(1, outcomes.size)
        assertTrue("按取消语义上报", outcomes[0].cancelled)

        // 释放后同一个会话可以重新开始任务。
        assertTrue(
            controller.start(
                7,
                work = { },
                cleanup = {},
                onFinished = { _, _ -> },
            ),
        )
        dispatcher.runCurrent()
    }
}
