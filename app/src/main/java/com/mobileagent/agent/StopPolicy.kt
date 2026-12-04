package com.mobileagent.agent

import kotlinx.coroutines.CancellationException

/**
 * 协作式停止策略（2026-10-31，P0 取消竞态根因修复；纯逻辑，可单测）。
 *
 * 背景：真机两次 native SIGABRT 都发生在"点暂停 → 硬取消"之后：
 * abort message 为 `Throwing new exception ... with unexpected pending exception:
 * kotlinx.coroutines.JobCancellationException: LazyStandaloneCoroutine was cancelled`，
 * 栈里是 `art::ThrowArrayIndexOutOfBoundsException ← art::interpreter::ExecuteSwitchImplCpp
 * ← com.mobileagent.agent.AgentLoop$run$1.invokeSuspend`。
 * 即：**硬取消把取消异常注入到巨型状态机的任意点**，ART 解释器带着未消费的 pending exception
 * 继续执行并越界 → abort。
 *
 * 对策见 [StopBoundary] + `RunCoordinator.stop()`（先请求、超时兜底硬取消）。
 */
internal object StopPolicy {

    /**
     * 硬取消超时：协作式停止请求后，若任务 15 秒内仍未退出（例如某个工具不响应取消、
     * 或卡在不可中断的 IO），才退回硬取消。取 15s 的理由：
     * - 用户点"暂停"到界面变为"已停止"要在这段时间内完成，超过 20s 体验不可接受；
     * - 但流式生成/工具执行的安全点通常 1~2s 就能到，15s 只覆盖"卡住"的极端情况。
     */
    const val HARD_CANCEL_TIMEOUT_MS = 15_000L

    /**
     * 强制释放超时（2026-11-08 晚真机 bug）：硬取消后若任务**仍未结束**（卡在不可中断 IO，
     * 生命周期协程永远等不到返回），再等这么久就把会话从"运行中/停止中"里强制释放，
     * 让用户能继续发消息——否则界面会永远停在"正在停止 · 等待当前步骤返回"。
     */
    const val FORCE_RELEASE_TIMEOUT_MS = 10_000L


    /**
     * 是否到了"必须硬取消"的时间。
     *
     * @param busy 任务是否仍在运行（已经结束就不要再 cancel，避免误伤下一轮）
     * @param stopRequestedAt 停止请求时刻（毫秒）；null = 没请求过协作式停止
     * @param now 当前时刻（毫秒，测试可注入）
     */
    fun hardCancelDue(
        busy: Boolean,
        stopRequestedAt: Long?,
        now: Long,
        timeoutMs: Long = HARD_CANCEL_TIMEOUT_MS,
    ): Boolean {
        if (!busy || stopRequestedAt == null) return false
        if (timeoutMs <= 0L) return true
        return now - stopRequestedAt >= timeoutMs
    }
}

/**
 * 协作式停止的**唯一判定入口**：在安全边界调用，已被请求停止就抛 [CancellationException]。
 *
 * 为什么抛 CancellationException 而不是自定义异常：它会让 flow 走既有取消收尾链路
 * （RunJournalStore 记 cancelled / gate 取消 / BackgroundCleanup），
 * RunCoordinator 与 UI 的 `cancelling` 语义完全不变；自定义异常会被当成"任务失败"弹错误。
 *
 * 注意：**不要在 catch (t: Throwable) 或 runCatching 里调用后继续执行**——
 * 抛出的取消异常必须继续上抛（协程取消语义），否则又回到"已挂取消异常还继续跑"的老问题。
 */
internal object StopBoundary {

    /** 边界检查：已请求停止 → 抛 CancellationException，正常走取消收尾。 */
    fun throwIfRequested(conversationId: Long?) {
        if (com.mobileagent.tools.RunContextHolder.isStopRequested(conversationId)) {
            throw CancellationException("用户请求停止（协作式停止）")
        }
    }

    /**
     * 是否已请求停止（**不抛异常**，2026-11-01 停止安全点补齐）。
     *
     * 用途：工具**执行期间**没有安全点，`AgentLoop.executeToolBatch` 的 `guidanceMonitor`
     * 每 100ms 用这个轮询；命中后取消当前工具协程，用户点停止不必干等 15s watchdog 硬取消。
     *
     * 语义分工：这里只负责"尽快中断正在跑的工具"，**收尾仍然只由 [throwIfRequested] 在
     * 批次边界统一抛取消**——不在两处各写一套取消收尾，避免回到"已挂取消异常还继续跑"的
     * 旧形态（见 [StopPolicy] 文件头）。
     */
    fun isRequested(conversationId: Long?): Boolean =
        com.mobileagent.tools.RunContextHolder.isStopRequested(conversationId)
}
