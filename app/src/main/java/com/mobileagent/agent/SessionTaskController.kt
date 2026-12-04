package com.mobileagent.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns a session from reservation through cleanup, including time waiting for a run slot.
 * Cancel the worker, never the lifecycle job: even cancellation before work starts must
 * run cleanup, and callers deleting a conversation must be able to join that cleanup.
 */
internal class SessionTaskController(private val scope: CoroutineScope) {
    data class Outcome(val cancelled: Boolean, val failure: Throwable?)

    private class Task {
        lateinit var worker: Job
        lateinit var lifecycle: Job
        val finished = CompletableDeferred<Unit>()
        @Volatile var stopRequested = false
        @Volatile var failure: Throwable? = null
        var cancelling = false
        lateinit var onFinished: (Outcome, Boolean) -> Unit
    }

    private val lock = Any()
    private val tasks = HashMap<Long, Task>()
    private val holds = HashMap<Long, Int>()

    /** Serialize short decisions (enqueue/start/stop) with completion's next-run choice. */
    fun <T> coordinate(action: () -> T): T = synchronized(lock, action)

    fun isBusy(id: Long): Boolean = synchronized(lock) { id in tasks }
    fun isHeld(id: Long): Boolean = synchronized(lock) { id in holds }
    fun hasTasks(): Boolean = synchronized(lock) { tasks.isNotEmpty() }

    fun start(
        id: Long,
        onReserved: () -> Unit = {},
        work: suspend () -> Unit,
        cleanup: suspend (Outcome) -> Unit,
        onFinished: (Outcome, Boolean) -> Unit,
    ): Boolean {
        val task = synchronized(lock) {
            if (id in tasks || id in holds || !scope.isActive) return false
            Task().also { task ->
                task.onFinished = onFinished
                task.worker = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        work()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        task.failure = failure
                    }
                }
                task.lifecycle = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        task.worker.start()
                        task.worker.join()
                    } finally {
                        withContext(NonCancellable) {
                            // Also cover application-scope cancellation while work is running.
                            if (!task.worker.isCompleted) task.worker.cancelAndJoin()
                            try {
                                cleanup(outcome(task))
                            } catch (failure: Throwable) {
                                if (task.failure == null) task.failure = failure
                            }
                        }
                    }
                }
                tasks[id] = task
                onReserved()
                task.lifecycle.invokeOnCompletion {
                    synchronized(lock) {
                        finish(id, task)
                    }
                }
            }
        }
        task.lifecycle.start()
        return true
    }

    fun cancel(id: Long, afterCancel: () -> Unit = {}): Boolean = synchronized(lock) {
        val task = tasks[id] ?: return false
        task.stopRequested = true
        // Main.immediate may finish the worker synchronously inside cancel(). Delay
        // continuation until old approval/question gates have also been cancelled.
        task.cancelling = true
        try {
            task.worker.cancel()
            afterCancel()
        } finally {
            task.cancelling = false
            if (task.lifecycle.isCompleted) finish(id, task)
        }
        true
    }

    private fun outcome(task: Task) = Outcome(task.stopRequested || task.worker.isCancelled, task.failure)

    /** Called under lock; finished includes the completion callback and its queue writes. */
    private fun finish(id: Long, task: Task) {
        if (tasks[id] !== task || task.cancelling) return
        tasks.remove(id)
        try {
            task.onFinished(outcome(task), id !in holds)
        } finally {
            task.finished.complete(Unit)
        }
    }

    /**
     * 强制释放一个卡死的任务（2026-11-08 晚真机 bug：停止后界面永远"正在停止"）。
     *
     * 语义：
     * - 从任务表移除 → [isBusy] 立刻变 false，用户能继续发消息/切换会话；
     * - 主动调用 onFinished（等价"已取消"）→ RunCoordinator 会清 cancelling/running、恢复队列；
     * - 生命周期协程照旧取消（卡在不可中断 IO 的线程可能稍后才真正退出，但**不再锁住 UI**）。
     * 只作为硬取消后再超时的最后手段使用，不替代正常取消路径。
     */
    fun forceRelease(id: Long, afterRelease: () -> Unit = {}): Boolean = synchronized(lock) {
        val task = tasks[id] ?: return false
        task.stopRequested = true
        runCatching { task.worker.cancel() }
        tasks.remove(id)
        runCatching { task.onFinished(Outcome(cancelled = true, failure = task.failure), id !in holds) }
        task.finished.complete(Unit)
        runCatching { task.lifecycle.cancel() }
        runCatching { afterRelease() }
        true
    }

    /** Suppress automatic continuations until cleanup and the caller's final flush finish. */
    suspend fun cancelAndJoin(
        id: Long,
        afterCancel: () -> Unit = {},
        afterStopped: suspend () -> Unit = {},
    ) {
        val task = synchronized(lock) {
            holds[id] = (holds[id] ?: 0) + 1
            tasks[id]?.also {
                it.stopRequested = true
                it.worker.cancel()
            }
        }
        try {
            try {
                afterCancel()
            } finally {
                withContext(NonCancellable) {
                    // A Job can report completed while its completion handlers are still
                    // running on another thread. Wait for our callback barrier as well.
                    task?.lifecycle?.start()
                    task?.finished?.await()
                    afterStopped()
                }
            }
        } finally {
            synchronized(lock) {
                val remaining = (holds[id] ?: 1) - 1
                if (remaining == 0) holds.remove(id) else holds[id] = remaining
            }
        }
    }
}
