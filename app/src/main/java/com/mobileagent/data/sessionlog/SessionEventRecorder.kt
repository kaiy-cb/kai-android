package com.mobileagent.data.sessionlog

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

/**
 * 会话事件日志的**异步旁路写入器**（DSH session log 设计的 KAI 侧实现）。
 *
 * 使用方式：`recorder.record(conversationId, type, payload)`，**非挂起、不阻塞、不抛异常**。
 * 事件进无界队列，由单协程按顺序追加到 [SessionEventLog]（单写者保证 seq 连续）；
 * 写入失败只记录 [lastError]，绝不影响 Agent 主流程（S11：旁路不能拖垮主路径）。
 *
 * 测试/收尾可用 [flush] 等待队列排空；App 退出前可调用 [close]。
 */
class SessionEventRecorder(
    private val log: SessionEventLog?,
) {

    private sealed interface Command {
        class Record(val conversationId: Long, val type: String, val payload: JsonObject) : Command
        class Barrier(val done: CompletableDeferred<Unit>) : Command
        data object Close : Command
    }

    private val channel: Channel<Command>? =
        if (log != null) Channel(Channel.UNLIMITED) else null
    private val scope: CoroutineScope? =
        if (log != null) CoroutineScope(SupervisorJob() + Dispatchers.IO) else null
    private val worker: Job? = scope?.let { s ->
        val ch = channel!!
        s.launch { runLoop(ch) }
    }

    /** 最近一次写入失败的原因（诊断/测试用；null = 没有失败或尚未写）。 */
    @Volatile
    var lastError: String? = null
        private set

    private val dropped = AtomicLong(0)

    /** 队列满/已关闭导致的丢弃数（无界队列时仅在关闭后计数）。 */
    val droppedCount: Long get() = dropped.get()

    val enabled: Boolean get() = log != null

    /** 记录一条事件；失败/关闭时静默丢弃并计数，绝不抛异常。 */
    fun record(conversationId: Long, type: String, payload: JsonObject = JsonObject(emptyMap())) {
        val ch = channel ?: return
        val sent = ch.trySend(Command.Record(conversationId, type, payload))
        if (!sent.isSuccess) dropped.incrementAndGet()
    }

    /** 等待此前记录的事件全部落盘（超时 5s，返回是否排空）。 */
    suspend fun flush(): Boolean {
        val ch = channel ?: return true
        val done = CompletableDeferred<Unit>()
        if (!ch.trySend(Command.Barrier(done)).isSuccess) return false
        return withTimeoutOrNull(5_000) { done.await() } != null
    }

    /**
     * 读取某会话**已落盘**的事件（P0.3 轮末卡片在 App 重启后的回看来源）。
     *
     * 为什么在这里读而不是让 UI 直接拿 [SessionEventLog]：
     * 读路径要跟着写路径收口（同一把锁、同一份实例），UI 不接触文件细节；
     * 失败/日志禁用一律返回空列表——读旁路不能把界面搞崩（S11）。
     */
    suspend fun readEvents(conversationId: Long): List<SessionEventEnvelope> =
        withContext(Dispatchers.IO) {
            runCatching { log?.read(conversationId)?.events.orEmpty() }.getOrDefault(emptyList())
        }

    /** 停止接收新事件（已入队的事件仍会被写完，取决于 worker 是否已被取消）。 */
    fun close() {
        channel?.trySend(Command.Close)
    }

    private suspend fun runLoop(ch: Channel<Command>) {
        val sink = log!! // 只有 log != null 时才创建队列与 worker
        for (cmd in ch) {
            when (cmd) {
                is Command.Record -> {
                    val ok = sink.append(cmd.conversationId, cmd.type, cmd.payload)
                    if (!ok) lastError = "append failed: ${cmd.type}"
                }
                is Command.Barrier -> cmd.done.complete(Unit)
                Command.Close -> break
            }
        }
    }

    companion object {
        /** 无日志实现：单测/未接线场景使用（record 直接丢弃）。 */
        fun disabled(): SessionEventRecorder = SessionEventRecorder(null)
    }
}
