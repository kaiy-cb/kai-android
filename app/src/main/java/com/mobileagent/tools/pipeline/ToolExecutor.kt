package com.mobileagent.tools.pipeline

import com.mobileagent.llm.LlmToolCall
import com.mobileagent.tools.ToolResult
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 工具批次执行器（DSH 工具流水线移植 P1.1-b，纯 JVM：不依赖 Android / ToolRegistry）。
 *
 * 职责单一：**调度与结算**。真正怎么跑工具由调用方传进来的 [execute] 决定（注册表、权限、
 * 审计、事件都在外面），所以这个类可以脱离 Android 单测，也可以被子代理/后台任务复用。
 *
 * 语义约定（对齐 DSH `ToolExecutor.execute` 的几条硬约束 + KAI S11 防御性工程）：
 * 1. **并发上限**：同批最多 `concurrency.coerceAtLeast(1)` 个调用同时执行；结果**按输入顺序**
 *    返回（不是完成顺序）。
 * 2. **批次必须停稳**：`runBatch` 返回/抛异常前，本批启动的所有协程都已结束（结构化作
 *    用域保证），不留下后台协程。
 * 3. **取消不吞**：调用方取消、或 [execute] 自己抛 [CancellationException]，一律继续上抛；
 *    绝不转成普通"工具执行异常"结果。工具主动取消且批次未被取消时，按现有 `AgentLoop`
 *    并行分支的约定**整批取消**（取消其余调用后再上抛）。
 * 4. **事件契约**：`onStarted` 每个调用**至多一次**（真正开始执行前）；`onFinished`
 *    每个调用**恰好一次**（成功 / 普通异常 / 超时 / 批次取消都算）。批次被取消时，
 *    已启动但没结算的调用会补一条"任务已结束，此工具未完成"的收尾（与 `AgentLoop`
 *    现有 `executeToolBatch` 的 finally 文案一致），未启动的排队调用也会补一条，
 *    保证每个 tool_call 都有结果、历史配对不悬空。
 * 5. **超时只对声明了预算的工具生效**：[timeoutOf] 返回 null = 不限时；预算到点得到一条
 *    超时错误结果，其余调用继续。超时与取消必须区分：取消优先（CE 不吞）。
 * 6. **回调隔离**：`onStarted` / `onFinished` 的异常不会中断批次（S11 分发器隔离回调异常），
 *    通过可选的 [onCallbackError] 上报给调用方；取消收尾阶段连异常都不会中断剩余结算。
 * 7. **诊断与用户文案分离**：工具抛普通异常时，模型/用户只看到友好文案；原始异常只通过
 *    [runBatch] 的 `onExecutionError` 交给调用方打 logcat（取消路径不调用）。
 *
 * 明确不做（由调用方负责）：
 * - 不切换调度器：`execute` 里的 IO/阻塞工作请自行 `withContext(Dispatchers.IO)`，与现有
 *   `AgentLoop` 并行分支 `async(Dispatchers.IO)` 等价；
 * - 不做参数解析 / 权限 / 审批 / 审计 / 事件发射，只透传 [LlmToolCall]；
 * - 不做批次级冲突检测（那是 `ToolParallel` 的活）。
 */
object ToolExecutor {

    /** 默认并发上限（调用方不特别指定时按这个给）。 */
    const val DEFAULT_CONCURRENCY = 4

    /** 工具抛普通异常时给模型/用户看的文案（与 `AgentLoop` 并行分支完全一致，不暴露异常类名/堆栈）。 */
    const val MESSAGE_TOOL_FAILED = "工具执行异常，本步已中止。可以点「继续」重试，或换个方式。"

    /**
     * 批次被取消时，未结算调用的收尾文案（与 `AgentLoop.executeToolBatch` 的 finally 一致）：
     * 任务已结束，工具没有返回结果，继续前要检查实际状态。
     */
    const val MESSAGE_BATCH_INTERRUPTED = "[任务已结束，此工具未完成；继续前请检查实际状态]"

    /** 单个调用的结算结果；与输入的 [LlmToolCall] 一一对应、顺序一致。 */
    data class BatchOutcome(
        val call: LlmToolCall,
        val result: ToolResult,
        val elapsedMs: Long,
        /** 该调用是否真正开始执行（false = 批次取消前还在排队，`execute` 没被调用）。 */
        val started: Boolean = true,
        /** 结果是否由本调用的超时预算产生（与 [ToolResult.ok] 正交上报，见 S11）。 */
        val timedOut: Boolean = false,
        /** 本批给该调用生效的超时预算（毫秒）；null = 未设超时。 */
        val timeoutMs: Long? = null,
    )

    /** 超时错误结果文案；[timeoutMs] 会换算成秒（整秒不带小数，否则保留 1 位小数）。 */
    fun timeoutMessage(timeoutMs: Long): String =
        "工具执行超时（${secondsText(timeoutMs)} 秒），已中止该调用。可以重试或换一种方式。"

    /**
     * 执行一整批工具调用。
     *
     * @param calls 模型这一步给出的原始调用（顺序就是结果顺序）。
     * @param concurrency 并发上限；<= 0 按 1 处理（等价串行）。
     * @param execute 单次执行回调（由调用方提供，里面可以跑真实 ToolRegistry，也可以单测替身）。
     * @param timeoutOf 单次调用的超时预算（毫秒）；返回 null = 不设超时（长命令类工具的默认）。
     *   回调自身抛异常时按"不设超时"处理（安全默认，不把整批打成失败）。
     * @param onStarted 该调用真正开始执行前回调（每个调用至多一次）。
     * @param onFinished 该调用结算时回调（每个调用恰好一次，含取消收尾）。
     * @param onCallbackError 事件回调抛非取消异常时的观察出口（默认丢弃）。
     * @param onExecutionError **普通执行异常**的诊断出口（调用方用来打 logcat，绝不进模型/用户文案）。
     *   只对非 [CancellationException] 的异常调用一次；取消路径不调用；回调自身异常被隔离。
     * @return 按 [calls] 顺序排列的结算结果。
     * @throws CancellationException 调用方取消，或某次 [execute] 主动取消（整批取消后上抛）。
     */
    suspend fun runBatch(
        calls: List<LlmToolCall>,
        concurrency: Int,
        execute: suspend (LlmToolCall) -> ToolResult,
        timeoutOf: (String) -> Long? = { null },
        onStarted: suspend (LlmToolCall) -> Unit = {},
        onFinished: suspend (LlmToolCall, ToolResult, Long) -> Unit = { _, _, _ -> },
        onCallbackError: ((Throwable) -> Unit)? = null,
        onExecutionError: ((LlmToolCall, Throwable) -> Unit)? = null,
    ): List<BatchOutcome> {
        // 0 调用退化：不启动协程、不触发任何回调。
        if (calls.isEmpty()) return emptyList()

        val states = Array(calls.size) { CallState() }
        try {
            coroutineScope {
                val batchJob = checkNotNull(currentCoroutineContext()[Job]) {
                    "ToolExecutor.runBatch 必须在带 Job 的协程里调用"
                }
                // 并发槽位：上限 coerceAtLeast(1)；再按调用数封顶（多出来的槽位没有意义）。
                val slots = Semaphore(concurrency.coerceAtLeast(1).coerceAtMost(calls.size))
                calls.indices.map { index ->
                    async {
                        slots.withPermit {
                            runOne(
                                call = calls[index],
                                batchJob = batchJob,
                                execute = execute,
                                timeoutOf = timeoutOf,
                                onStarted = onStarted,
                                onFinished = onFinished,
                                onCallbackError = onCallbackError,
                                onExecutionError = onExecutionError,
                                state = states[index],
                            )
                        }
                    }
                }.awaitAll()
            }
        } catch (failure: Throwable) {
            // 取消 / 内部失败：先把"已启动但没结算"（以及还没轮到）的调用补齐 finish，
            // 保证 tool_call 与 tool_result 一一配对。NonCancellable 是关键——在已取消的
            // 协程里调 suspend 回调会立刻抛 CE，等于什么都没结算（S11 dispose 必须完全停稳）。
            // coroutineScope 退出时已经等待全部 child 停稳，所以这里不会留下后台协程。
            withContext(NonCancellable) {
                settleUnfinished(calls, states, onFinished, onCallbackError)
            }
            // 取消异常继续上抛，绝不吞成普通错误结果。
            throw failure
        }

        // 正常路径：每个调用都必须有结算（runOne 保证）；防御性兜底避免 !! 崩溃。
        return calls.mapIndexed { index, call ->
            states[index].outcome ?: interruptedOutcome(call)
        }
    }

    /** 单个调用的可变结算状态（跨协程访问，用原子量保证"恰好一次"）。 */
    private class CallState {
        val started = AtomicBoolean(false)
        val finished = AtomicBoolean(false)
        val startNanos = AtomicLong(0L)

        @Volatile
        var outcome: BatchOutcome? = null
    }

    /**
     * 在拿到并发槽位后执行一个调用。返回时该调用一定已有 [CallState.outcome]；
     * 抛 [CancellationException] 时由 [settleUnfinished] 补收尾。
     */
    private suspend fun runOne(
        call: LlmToolCall,
        batchJob: Job,
        execute: suspend (LlmToolCall) -> ToolResult,
        timeoutOf: (String) -> Long?,
        onStarted: suspend (LlmToolCall) -> Unit,
        onFinished: suspend (LlmToolCall, ToolResult, Long) -> Unit,
        onCallbackError: ((Throwable) -> Unit)?,
        onExecutionError: ((LlmToolCall, Throwable) -> Unit)?,
        state: CallState,
    ) {
        // started 先置位再接 onStarted：即使 onStarted 期间被取消，收尾也知道"这是已启动的调用"。
        state.started.set(true)
        state.startNanos.set(System.nanoTime())

        var timeoutMs: Long? = null
        var timedOut = false
        var result: ToolResult = ToolResult.error(MESSAGE_TOOL_FAILED)
        try {
            invokeCallback(onCallbackError) { onStarted(call) }
            currentCoroutineContext().ensureActive()

            val budget = declaredTimeout(timeoutOf, call.name)
            timeoutMs = budget
            result = if (budget == null) {
                // 不设超时：完全靠工具自身可取消（长命令类工具）。
                execute(call)
            } else {
                val settled = withTimeoutOrNull(budget) { execute(call) }
                if (settled != null) {
                    settled
                } else {
                    // withTimeoutOrNull 返回 null = 本调用的超时预算到点。但"批次/调用方取消"
                    // 必须优先于"工具超时"：取消异常不能被当成超时结果吞掉，所以再确认一次
                    // 外层仍 active（被取消时 ensureActive 直接抛 CE，走上抛路径）。
                    currentCoroutineContext().ensureActive()
                    timedOut = true
                    ToolResult.error(timeoutMessage(budget))
                }
            }
        } catch (ce: CancellationException) {
            // 工具主动抛 CE 且批次本身没被取消：按现有 AgentLoop 并行分支的约定整批取消
            // （先取消本批其余调用，再把 CE 上抛给调用方；绝不转成普通错误结果）。
            if (currentCoroutineContext().isActive) {
                batchJob.cancel(ce)
            }
            throw ce
        } catch (failure: Throwable) {
            // 普通异常：该调用得到友好错误结果（不暴露类名/堆栈），其余调用继续；
            // 原始异常只走诊断出口（调用方打 logcat），绝不进模型/用户可见文案。
            result = ToolResult.error(MESSAGE_TOOL_FAILED)
            reportExecutionError(onExecutionError, call, failure)
        }

        val elapsedMs = elapsedSince(state.startNanos.get())
        // 先占住"恰好一次"再回调：回调哪怕抛异常/被取消，也不会二次结算。
        if (!state.finished.compareAndSet(false, true)) return
        state.outcome = BatchOutcome(
            call = call,
            result = result,
            elapsedMs = elapsedMs,
            started = true,
            timedOut = timedOut,
            timeoutMs = timeoutMs,
        )
        try {
            onFinished(call, result, elapsedMs)
        } catch (ce: CancellationException) {
            if (currentCoroutineContext().isActive) batchJob.cancel(ce)
            throw ce
        } catch (failure: Throwable) {
            reportCallbackError(onCallbackError, failure)
        }
    }

    /** 批次异常退出时，给每个还没结算的调用补一条"未完成"收尾（运行在 NonCancellable 里）。 */
    private suspend fun settleUnfinished(
        calls: List<LlmToolCall>,
        states: Array<CallState>,
        onFinished: suspend (LlmToolCall, ToolResult, Long) -> Unit,
        onCallbackError: ((Throwable) -> Unit)?,
    ) {
        calls.forEachIndexed { index, call ->
            val state = states[index]
            if (!state.finished.compareAndSet(false, true)) return@forEachIndexed
            val started = state.started.get()
            val elapsedMs = if (started) elapsedSince(state.startNanos.get()) else 0L
            val result = ToolResult.error(MESSAGE_BATCH_INTERRUPTED)
            state.outcome = BatchOutcome(
                call = call,
                result = result,
                elapsedMs = elapsedMs,
                started = started,
                timedOut = false,
                timeoutMs = null,
            )
            try {
                onFinished(call, result, elapsedMs)
            } catch (failure: Throwable) {
                // 取消收尾阶段：连 CancellationException 在内一律不中断剩余结算
                // （NonCancellable 上下文里没有真正的取消；监听器自己恢复自己的状态）。
                reportCallbackError(onCallbackError, failure)
            }
        }
    }

    /** 正常返回路径的兜底（理论上不会用到；宁可给出可解释结果也不抛 NPE）。 */
    private fun interruptedOutcome(call: LlmToolCall): BatchOutcome = BatchOutcome(
        call = call,
        result = ToolResult.error(MESSAGE_BATCH_INTERRUPTED),
        elapsedMs = 0L,
        started = false,
        timedOut = false,
        timeoutMs = null,
    )

    private suspend fun invokeCallback(
        onCallbackError: ((Throwable) -> Unit)?,
        block: suspend () -> Unit,
    ) {
        try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (failure: Throwable) {
            reportCallbackError(onCallbackError, failure)
        }
    }

    private fun reportCallbackError(onCallbackError: ((Throwable) -> Unit)?, failure: Throwable) {
        try {
            onCallbackError?.invoke(failure)
        } catch (_: Throwable) {
            // 观察者自身异常不得影响批次（S11：隔离回调异常）。
        }
    }

    /** 普通执行异常的诊断上报（调用方打 logcat 用）；回调异常同样隔离，不影响批次。 */
    private fun reportExecutionError(
        onExecutionError: ((LlmToolCall, Throwable) -> Unit)?,
        call: LlmToolCall,
        failure: Throwable,
    ) {
        try {
            onExecutionError?.invoke(call, failure)
        } catch (_: Throwable) {
            // 诊断出口自身异常不得影响批次（也不该改变工具结果）。
        }
    }

    /** 读取该工具的超时预算；非正数/回调异常按"不设超时"处理（安全默认）。 */
    private fun declaredTimeout(timeoutOf: (String) -> Long?, toolName: String): Long? =
        try {
            timeoutOf(toolName)?.takeIf { it > 0L }
        } catch (_: Throwable) {
            null
        }

    private fun elapsedSince(startNanos: Long): Long =
        ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(0L)

    /** 毫秒 → 秒的展示：整秒不带小数，否则保留 1 位（统一 `Locale.US`，不受系统语言影响）。 */
    private fun secondsText(timeoutMs: Long): String {
        val safe = timeoutMs.coerceAtLeast(0L)
        return if (safe % 1_000L == 0L) {
            (safe / 1_000L).toString()
        } else {
            String.format(Locale.US, "%.1f", safe / 1_000.0)
        }
    }
}
