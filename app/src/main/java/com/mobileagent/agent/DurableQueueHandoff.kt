package com.mobileagent.agent

/**
 * Keeps requests in the recoverable queue until the storage transaction accepts them.
 * Queue snapshots are evaluated when their ordered write executes, never when scheduled.
 * This prevents older snapshots from resurrecting a successfully accepted request.
 */
internal class DurableQueueHandoff<T : Any>(
    private val writes: SessionWriteQueue,
    private val lock: Any,
    private val visibleQueue: (Long) -> List<T>,
    private val saveQueue: suspend (Long, List<T>) -> Unit,
    /** Must atomically insert the user message and replace the recoverable queue. */
    private val accept: suspend (Long, T, List<T>) -> Long,
) {
    class Lease<T>(val item: T) {
        internal var messageId: Long? = null
    }

    private val pending = HashMap<Long, MutableList<Lease<T>>>()
    private val failed = HashSet<Long>()

    /** Identity distinguishes two intentionally identical user requests. */
    fun reserve(id: Long, item: T): Lease<T> = synchronized(lock) {
        val list = pending.getOrPut(id) { mutableListOf() }
        list.firstOrNull { it.item === item } ?: Lease(item).also { list.add(it) }
    }

    private fun snapshot(id: Long, excluding: Lease<T>? = null): List<T> =
        pending[id].orEmpty().filter { it !== excluding }.map { it.item } + visibleQueue(id)

    fun persist(id: Long) {
        writes.submit(id) {
            val snapshot = synchronized(lock) { snapshot(id) }
            try {
                saveQueue(id, snapshot)
            } catch (_: Exception) {
                // Keep the in-memory source. A later snapshot or accept can retry it.
                synchronized(lock) { failed.add(id) }
            }
        }
    }

    suspend fun commit(id: Long, lease: Lease<T>): Long = writes.execute(id) {
        val existing = synchronized(lock) { lease.messageId }
        if (existing != null) return@execute existing
        val remaining = synchronized(lock) {
            check(pending[id]?.any { it === lease } == true) { "Request is no longer reserved" }
            snapshot(id, excluding = lease)
        }
        try {
            val messageId = accept(id, lease.item, remaining)
            // This ACK belongs to the same non-cancellable ordered operation. No
            // later snapshot can run between the commit and dropping its source.
            synchronized(lock) {
                lease.messageId = messageId
                pending[id]?.remove(lease)
                if (pending[id].isNullOrEmpty()) pending.remove(id)
            }
            messageId
        } catch (error: Throwable) {
            synchronized(lock) { failed.add(id) }
            throw error
        }
    }

    /** Return unaccepted requests to the visible queue on stop/failure/task completion. */
    fun releaseUncommitted(id: Long, except: T? = null): List<T> = synchronized(lock) {
        val list = pending[id] ?: return@synchronized emptyList()
        val released = list.filter { it.item !== except }
        list.removeAll(released.toSet())
        if (list.isEmpty()) pending.remove(id)
        released.map { it.item }
    }

    fun release(id: Long, item: T) = synchronized(lock) {
        pending[id]?.removeAll { it.item === item }
        if (pending[id].isNullOrEmpty()) pending.remove(id)
    }

    fun takeFailure(id: Long): Boolean = synchronized(lock) { failed.remove(id) }

    fun clear(id: Long) = synchronized(lock) {
        pending.remove(id)
        failed.remove(id)
        Unit
    }
}
