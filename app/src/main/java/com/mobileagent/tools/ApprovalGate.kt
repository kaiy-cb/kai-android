package com.mobileagent.tools

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 工具执行审批闸门：高风险操作在执行前挂起，等用户在界面上确认。
 *
 * AgentLoop 在工具执行前调用 [requestApproval]；ChatScreen 观察 [pending] 并渲染确认条；
 * 用户点击允许/拒绝后调用 [approve]/[reject] 唤醒挂起的协程。
 * 任务被取消时调用 [cancelAll]，避免永久挂起。
 */
@Singleton
class ApprovalGate internal constructor(private val nowNanos: () -> Long) {

    @Inject
    constructor() : this(System::nanoTime)

    data class Pending(
        val id: Long,
        val toolName: String,
        /** 展示给用户的命令/操作摘要 */
        val summary: String,
        /** 为什么需要确认 */
        val reason: String,
        /**
         * 同意之后会发生什么（具体后果，不是"允许执行"这种空话）。
         *
         * 用户明确要求：审批卡片必须写清**为什么申请、同意会怎样、拒绝会怎样**，
         * 他才能判断该不该同意。只给一个"允许/拒绝"两个按钮 = 让他瞎猜。
         */
        val ifApproved: String = "",
        /** 拒绝之后会发生什么（任务会停下？会换别的方式？） */
        val ifRejected: String = "",
        /**
         * 「以后这类不再问」的建议规则（形如 `allow run_shell pm list *`）。
         *
         * 为空表示这条操作**不提供**"记住"（例如 AI 自己都说不清影响的那种），
         * 界面上就不显示那个入口 —— 与其给一个用不了的按钮，不如不给。
         */
        val rememberRule: String = "",
        /**
         * 用户勾了"以后这类不再问"时，**怎样把规则落盘**。
         *
         * 用回调而不是让 [ApprovalGate] 直接写文件：闸门是纯 UI 状态机（好测、无依赖），
         * 落盘交给知道规则文件在哪的一侧（工具侧）。
         */
        val onRemember: (suspend () -> Unit)? = null,
        /** 会话归属，用于并行任务取消/审批时不串线。 */
        val conversationId: Long? = null,
    )

    private val lock = Any()
    private var counter = 0L
    private data class Waiter(val id: Long, val completion: CompletableDeferred<Boolean>)
    private val deferred = HashMap<Long?, Waiter>()

    /** 截断到上限，且**显式标出被截断**（审批卡上的说明少半句会影响判断）。 */
    private fun clip(text: String, max: Int): String =
        if (text.length <= max) text else text.take(max) + "…（说明过长已截断）"

    private val _pending = MutableStateFlow<Pending?>(null)
    val pending: StateFlow<Pending?> = _pending
    private val _pendingByConversation = MutableStateFlow<Map<Long?, Pending>>(emptyMap())
    val pendingByConversation: StateFlow<Map<Long?, Pending>> = _pendingByConversation.asStateFlow()

    private class WaitTiming(var elapsedNanos: Long = 0L)
    private val waitTimings = HashMap<Long?, WaitTiming>()

    /**
     * 用户点「拒绝」时附的一句话（为什么拒绝/希望怎么改）。
     *
     * 为什么需要：只回一个"用户拒绝了"，模型往往不知道**哪里不对**，换个更糟的方式重试；
     * 用户一句"会删数据，改用只读方式"能直接把它引到正确路线。
     * 用 map 暂存、由调用方在拿到拒绝结果后取走（取走即清，避免串到下一次审批）。
     */
    private val rejectNotes = HashMap<Long?, String>()

    /** 本次工具调用累计的审批等待耗时；并行会话各自计时。 */
    fun lastWaitMs(conversationId: Long? = RunContextHolder.conversationId): Long = synchronized(lock) {
        (waitTimings[conversationId]?.elapsedNanos ?: 0L) / 1_000_000L
    }

    /** 工具执行前调用。新计时对象也隔离尚未收尾的旧请求。 */
    fun resetWait(conversationId: Long? = RunContextHolder.conversationId) = synchronized(lock) {
        waitTimings[conversationId] = WaitTiming()
    }

    /** 挂起等待用户确认；返回 true=允许，false=拒绝（含任务取消）。 */
    suspend fun requestApproval(
        toolName: String,
        summary: String,
        reason: String,
        ifApproved: String = "",
        ifRejected: String = "",
        rememberRule: String = "",
        onRemember: (suspend () -> Unit)? = null,
        conversationId: Long? = RunContextHolder.conversationId,
    ): Boolean {
        val completion = CompletableDeferred<Boolean>()
        val (id, replaced, timing) = synchronized(lock) {
            // 上一次审批残留的附言不能带到这一次
            rejectNotes.remove(conversationId)
            counter += 1
            val newId = counter
            val pending = Pending(
                id = newId,
                toolName = toolName,
                summary = summary.take(600),
                reason = reason,
                ifApproved = clip(ifApproved, 600),
                ifRejected = clip(ifRejected, 600),
                rememberRule = rememberRule,
                onRemember = onRemember,
                conversationId = conversationId,
            )
            val previous = deferred.put(conversationId, Waiter(newId, completion))
            _pendingByConversation.update { it + (conversationId to pending) }
            refreshGlobalPendingLocked()
            Triple(newId, previous, waitTimings.getOrPut(conversationId) { WaitTiming() })
        }
        replaced?.completion?.complete(false)
        val startedAt = nowNanos()
        return try {
            completion.await()
        } finally {
            val elapsed = (nowNanos() - startedAt).coerceAtLeast(0L)
            synchronized(lock) {
                if (waitTimings[conversationId] === timing) {
                    timing.elapsedNanos += elapsed
                }
                val current = deferred[conversationId]
                if (current?.id == id && current.completion === completion) {
                    deferred.remove(conversationId)
                    if (_pendingByConversation.value[conversationId]?.id == id) {
                        _pendingByConversation.update { it - conversationId }
                    }
                    refreshGlobalPendingLocked()
                }
            }
        }
    }

    /**
     * 用户点了「允许」，并且勾了「以后这类不再问」。
     *
     * 先落盘规则**再**放行：反过来的话，如果落盘失败，用户以为记住了、
     * 下次却还会被问（甚至更糟——他以为已经允许了就直接点了别的）。
     */
    suspend fun approveAndRemember(
        conversationId: Long? = _pending.value?.conversationId,
        requestId: Long? = null,
    ): Boolean {
        val p = synchronized(lock) {
            val waiter = deferred[conversationId]
            val pending = _pendingByConversation.value[conversationId]
            if (waiter != null && pending != null && pending.id == waiter.id &&
                (requestId == null || requestId == waiter.id)) pending else null
        } ?: return false
        try {
            p.onRemember?.invoke()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A failed rule write must not silently grant this approval.
            return false
        }
        return approve(conversationId, p.id)
    }

    /** 用户点「拒绝」并附一句说明（为什么拒绝/希望怎么改）。 */
    fun rejectWithNote(
        note: String,
        conversationId: Long? = _pending.value?.conversationId,
        requestId: Long? = null,
    ): Boolean {
        val text = note.trim().take(500)
        if (text.isNotEmpty()) {
            synchronized(lock) {
                val waiter = deferred[conversationId] ?: return false
                if (requestId != null && waiter.id != requestId) return false
                rejectNotes[conversationId] = text
            }
        }
        return reject(conversationId, requestId)
    }

    /** 取走并清空该会话最近一次拒绝的附言；没有返回 null。 */
    fun consumeRejectNote(conversationId: Long? = RunContextHolder.conversationId): String? =
        synchronized(lock) { rejectNotes.remove(conversationId) }

    fun approve(conversationId: Long? = _pending.value?.conversationId, requestId: Long? = null): Boolean =
        complete(conversationId, requestId, true)

    fun reject(conversationId: Long? = _pending.value?.conversationId, requestId: Long? = null): Boolean =
        complete(conversationId, requestId, false)

    private fun complete(conversationId: Long?, requestId: Long?, result: Boolean): Boolean = synchronized(lock) {
        val waiter = deferred[conversationId] ?: return@synchronized false
        if (requestId != null && waiter.id != requestId) return@synchronized false
        waiter.completion.complete(result)
    }

    /** 任务停止/页面销毁时调用，让挂起的工具立即返回"拒绝"而不是永远等待。 */
    fun cancelAll(conversationId: Long? = null) {
        val cancelled = synchronized(lock) {
            if (conversationId == null) {
                val all = deferred.values.toList()
                rejectNotes.clear()
                deferred.clear()
                _pendingByConversation.value = emptyMap()
                _pending.value = null
                all
            } else {
                rejectNotes.remove(conversationId)
                val removed = deferred.remove(conversationId)
                if (removed != null && _pendingByConversation.value[conversationId]?.id == removed.id) {
                    _pendingByConversation.update { it - conversationId }
                }
                refreshGlobalPendingLocked()
                listOfNotNull(removed)
            }
        }
        cancelled.forEach { it.completion.complete(false) }
    }

    private fun refreshGlobalPendingLocked() {
        _pending.value = _pendingByConversation.value.values.maxByOrNull { it.id }
    }
}
