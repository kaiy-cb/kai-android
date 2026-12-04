package com.mobileagent.agent

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Serializes persistence per session; joining the tail also joins every earlier write. */
internal class SessionWriteQueue(private val scope: CoroutineScope) {
    private val lock = Any()
    private val tails = HashMap<Long, Job>()

    fun submit(id: Long, write: suspend () -> Unit): Job {
        val job = synchronized(lock) {
            val previous = tails[id]
            scope.launch(start = CoroutineStart.LAZY) {
                previous?.join()
                write()
            }.also { current ->
                tails[id] = current
                current.invokeOnCompletion {
                    synchronized(lock) {
                        if (tails[id] === current) tails.remove(id)
                    }
                }
            }
        }
        job.start()
        return job
    }

    /** One ordered operation whose commit/result must survive cancellation of its caller. */
    suspend fun <T> execute(id: Long, write: suspend () -> T): T = withContext(NonCancellable) {
        val result = CompletableDeferred<Result<T>>()
        val job = submit(id) { result.complete(runCatching { write() }) }
        job.invokeOnCompletion { error ->
            if (error != null) result.complete(Result.failure(error))
        }
        result.await().getOrThrow()
    }

    suspend fun awaitIdle(id: Long) {
        while (true) {
            val tail = synchronized(lock) { tails[id] } ?: return
            tail.join()
        }
    }
}
