package com.mobileagent.tools

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ThreadContextElement

/**
 * 当前工具调用的运行上下文：这套工具调用来自**哪个会话**、由**哪条助手消息**发起。
 *
 * 由 AgentLoop 在每次工具执行前 [enter]、执行完 [clear]：
 * - write_file / edit_file 的检查点（files/checkpoints/<会话>/<消息>/）靠它定位归处；
 * - spawn_agent 子代理里的工具审计靠它记到正确会话名下。
 *
 * 通过 coroutine context 在挂起/切线程时传递，不会被其他会话覆盖。
 */
object RunContextHolder {

    data class Context(val conversationId: Long?, val messageId: Long?, val runTag: String? = null)

    private val current = ThreadLocal<Context?>()

    /**
     * 协作式停止请求（2026-10-31，P0 取消竞态根因修复）。
     *
     * 为什么需要它：`AgentLoop.run()` 的 flow lambda 是编译器生成的巨型状态机
     * （崩溃栈里的 `AgentLoop$run$1.invokeSuspend`）。用户点"暂停"时旧实现直接
     * `Job.cancel()`，把 CancellationException 硬注入到任意挂起点；真机已两次观测到
     * "已挂取消异常的状态下 ART 再抛 ArrayIndexOutOfBounds → SIGABRT"。改成：
     * 调用方先置"请求停止"标志，AgentLoop 在安全边界（每步开始 / 流式每个事件 /
     * 工具批次边界 / 收尾前）自己抛 CancellationException，让状态机正常退出；
     * 硬取消只在超时（15s watchdog）后兜底。
     *
     * 为什么用 ConcurrentHashMap 而不是 ThreadLocal：停止请求来自 UI 线程，
     * 执行在 Default/IO 线程，两边必须看到同一份状态（[current] 只承载"这次工具调用属于谁"）。
     * 值 = 请求时刻，供 watchdog/单测判断是否超时。
     */
    private val stopRequests = java.util.concurrent.ConcurrentHashMap<Long, Long>()

    /** 记录一次"用户请求停止"（不清除历史，由下一次运行开始时清除）。 */
    fun requestStop(conversationId: Long) {
        stopRequests[conversationId] = System.currentTimeMillis()
    }

    /** 清除停止请求：**只在新一轮任务开始时调用**，避免上一轮的停止误杀下一轮。 */
    fun clearStopRequest(conversationId: Long) {
        stopRequests.remove(conversationId)
    }

    fun isStopRequested(conversationId: Long?): Boolean =
        conversationId != null && stopRequests.containsKey(conversationId)

    /** 停止请求发生的时刻（毫秒）；未请求返回 null。 */
    fun stopRequestedAt(conversationId: Long?): Long? =
        conversationId?.let { stopRequests[it] }

    /** 仅测试用：清空所有停止请求。 */
    internal fun clearAllStopRequests() {
        stopRequests.clear()
    }

    private class Element(private val value: Context) :
        ThreadContextElement<Context?>,
        AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Element>

        override fun updateThreadContext(context: CoroutineContext): Context? {
            val previous = current.get()
            current.set(value)
            return previous
        }

        override fun restoreThreadContext(context: CoroutineContext, oldState: Context?) {
            current.set(oldState)
        }
    }

    fun coroutineContext(
        conversationId: Long?,
        messageId: Long?,
        runTag: String? = null,
    ): CoroutineContext = Element(Context(conversationId, messageId, runTag))

    val conversationId: Long? get() = current.get()?.conversationId

    val messageId: Long? get() = current.get()?.messageId

    /** 本轮任务的唯一标记：写进 run_shell 的环境变量，任务结束时按它清理后台进程。 */
    val runTag: String? get() = current.get()?.runTag

    fun enter(conversationId: Long?, messageId: Long?, runTag: String? = null) {
        current.set(Context(conversationId, messageId, runTag))
    }

    fun clear() {
        current.remove()
    }
}
