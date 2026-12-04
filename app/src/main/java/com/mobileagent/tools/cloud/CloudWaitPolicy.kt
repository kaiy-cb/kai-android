package com.mobileagent.tools.cloud

/**
 * 云端长任务「长时间没有进展」询问策略（2026-11-13 用户要求）。
 *
 * 用户原话：云端编译/分析如果一直没返回，要提示"任务量可能大/服务端繁忙、请耐心等待"，
 * 并弹出「取消」「继续等待」两个按钮；点取消要真的在云端终止任务，点继续等待就继续等。
 *
 * 纯函数集中在这里（便于单测）：阈值、文案、是否该问。
 * 两个云端工具（cloud_run / cloud_ide）共用同一套节奏，避免一个 60 秒一个 5 分钟。
 */
internal object CloudWaitPolicy {

    /** 第一次询问：无进展 60 秒。 */
    const val FIRST_QUIET_MS: Long = 60_000L

    /** 用户选择"继续等待"之后的再次询问：3 分钟（不反复打断）。 */
    const val NEXT_QUIET_MS: Long = 180_000L

    /**
     * 排队中的询问阈值：15 分钟（2026-11-18 真机实测修正）。
     * 排队本来就是在等（单并发机器+前面有真实任务时等 10 分钟很正常），
     * 3 分钟就弹「要继续等待吗」是把正常等待误报成异常；且弹卡会挂起轮询，
     * 任务真跑完了流程也被卡在弹卡上（实测：6 秒完成的任务卡在弹卡等点击）。
     * 15 分钟仍值得问一次——那可能是队列真堵死了。
     */
    const val QUEUED_QUIET_MS: Long = 15 * 60_000L

    const val OPTION_WAIT = "继续等待"
    const val OPTION_CANCEL = "取消任务"

    /** 当前这次询问前，需要"安静"多久。 */
    fun quietThresholdMs(promptCount: Int, isQueued: Boolean = false): Long =
        when {
            isQueued -> QUEUED_QUIET_MS
            promptCount <= 0 -> FIRST_QUIET_MS
            else -> NEXT_QUIET_MS
        }

    /**
     * @param now 当前时间（毫秒时间戳）
     * @param lastProgressAt 最后一次看到进展（阶段/日志/任务数变化）的时间
     * @param lastPromptAt 最后一次询问的时间，0 表示还没问过
     * @param promptCount 已经问过几次
     * @param isQueued 当前是否在排队（排队等待是常态，阈值放宽到 [QUEUED_QUIET_MS]）
     */
    fun shouldAsk(
        now: Long,
        lastProgressAt: Long,
        lastPromptAt: Long,
        promptCount: Int,
        isQueued: Boolean = false,
    ): Boolean {
        val since = now - maxOf(lastProgressAt, lastPromptAt)
        return since >= quietThresholdMs(promptCount, isQueued)
    }

    /** 用户点的是"取消任务"（而不是继续等待/关闭弹窗）。 */
    fun isCancelAnswer(text: String): Boolean = text.trim() == OPTION_CANCEL

    /** 等待询问的文案：说清为什么慢、当前在哪一步、给两个选择。 */
    fun questionTitle(waitedMs: Long, stageLabel: String?): String {
        val minutes = (waitedMs.coerceAtLeast(0L) / 60_000L).coerceAtLeast(1L)
        val where = stageLabel?.takeIf { it.isNotBlank() }?.let { "当前：$it。" }.orEmpty()
        return "云端任务已经 $minutes 分钟没有新的进展，可能任务量较大或服务端正在排队。\n" +
            where + "要继续等待吗？"
    }
}
