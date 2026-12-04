package com.mobileagent.agent.workflow

import android.content.Context
import java.io.File

/**
 * 工作流 journal 的 **Android 入口**（仿 [com.mobileagent.agent.RunJournalStore] 的 object + Context 风格，
 * 避免给 AgentLoop/ToolRegistry 再加 DI 依赖——它们已经有 appContext）。
 *
 * 目录：`files/workflows/wf-<runId>.jsonl`（只追加；见 [WorkflowLog]）。
 */
object WorkflowJournalStore {

    fun dir(context: Context): File = File(context.filesDir, "workflow-journal")

    private fun log(context: Context): WorkflowLog = WorkflowLog(dir(context))

    fun start(context: Context, spec: WorkflowSpec): Boolean =
        runCatching { log(context).start(spec) }.getOrDefault(false)

    fun stepStarted(context: Context, runId: String, stepId: Int, now: Long = System.currentTimeMillis()): Boolean =
        runCatching { log(context).stepStarted(runId, stepId, now) }.getOrDefault(false)

    fun stepFinished(
        context: Context,
        runId: String,
        stepId: Int,
        ok: Boolean,
        summary: String,
        error: String?,
        durationMs: Long,
        now: Long = System.currentTimeMillis(),
    ): Boolean = runCatching {
        log(context).stepFinished(runId, stepId, ok, summary, error, durationMs, now)
    }.getOrDefault(false)

    fun finish(context: Context, runId: String, ok: Boolean, now: Long = System.currentTimeMillis()): Boolean =
        runCatching { log(context).finish(runId, ok, now) }.getOrDefault(false)

    fun read(context: Context, runId: String): WorkflowState? =
        runCatching { log(context).read(runId) }.getOrNull()

    fun unfinished(context: Context, conversationId: Long): WorkflowState? =
        runCatching { log(context).unfinished(conversationId) }.getOrNull()

    fun recent(context: Context, conversationId: Long, limit: Int = 10): List<WorkflowState> =
        runCatching { log(context).recent(conversationId, limit) }.getOrDefault(emptyList())

    /**
     * 给模型/提示词的一行"上次没跑完"事实（没有则 null）。
     *
     * 为什么放在运行时上下文快照里而不是 system：这是**易变事实**（一轮任务里可能从有到无），
     * 放 system 会让 prompt cache 前缀每轮抖动；放消息尾部快照正好。
     */
    fun unfinishedNotice(context: Context, conversationId: Long): String? {
        val state = unfinished(context, conversationId) ?: return null
        val plan = WorkflowPlan.planResume(state)
        val head = "未完成的团队任务 " + state.spec.runId +
            "（已完成 ${state.doneCount}/${state.total} 步" +
            (if (state.failedCount > 0) "、失败 ${state.failedCount} 步" else "") + "）"
        return head + "。" + plan.message + " 如需继续，调用 spawn_agents 并传 resume_run_id=" +
            state.spec.runId + "。"
    }
}
