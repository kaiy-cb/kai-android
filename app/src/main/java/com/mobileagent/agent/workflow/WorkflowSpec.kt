package com.mobileagent.agent.workflow

import kotlin.math.abs
import kotlinx.serialization.Serializable

/**
 * 声明式工作流的**纯逻辑**（DSH `workflow` 的 KAI 版第一步，MIT；见 docs/DESIGN-DURABLE-WORKFLOW.md）。
 *
 * 为什么是"声明式 DAG"而不是 DSH 的 JS 脚本：
 * - 手机端不能执行模型写的任意脚本（安全面不可控：无权访问上下文、无法审计副作用）；
 * - KAI 的 `spawn_agents` 已经是"步骤 + 依赖 + 并行"的执行器，模型写的 `tasks` 天然就是一份 DAG；
 * - 所以这里只补 DSH 工作流真正缺的两件事：**持久化 journal** 与 **process 被杀后的续跑**。
 *
 * 一个 [WorkflowSpec] = 一次 `spawn_agents` 调用的任务书快照（含每步完整任务正文），
 * 由 [WorkflowLog] 落盘；进程重启后用 [WorkflowPlan.planResume] 算出"还剩哪些步、能复用哪些交接"。
 */
@Serializable
data class WorkflowStep(
    /** 1-based，等于旧 `spawn_agents tasks` 的下标；续跑/依赖都用它，不另造 id。 */
    val id: Int,
    val title: String,
    val agentName: String,
    /** 角色名（AgentRole.name，如 RESEARCHER）；读端按名字兜底，避免枚举序变化。 */
    val roleId: String,
    val mode: String = "research",
    /** 子代理任务书正文（SpawnAgentsSpec.TaskSpec.task 原样）。 */
    val task: String,
    val acceptance: String? = null,
    val targetFiles: List<String> = emptyList(),
    val dependsOn: List<Int> = emptyList(),
)

/**
 * 一次工作流运行的完整身份（runId 稳定、可被模型/用户引用）。
 *
 * 注意：这是"身份 + 任务书"，不含运行状态；状态在事件流里（[WorkflowState]）。
 */
@Serializable
data class WorkflowSpec(
    val runId: String,
    val conversationId: Long,
    val teamName: String,
    val mission: String,
    val steps: List<WorkflowStep>,
    val createdAt: Long,
) {
    /**
     * 校验（返回 null 表示通过）。
     * 依赖规则：dependsOn 只能指向**更早**步骤（与 spawn_agents 语义一致，天然无环）。
     */
    fun validate(): String? {
        if (!RUN_ID_PATTERN.matches(runId)) {
            return "runId 非法（只允许字母/数字/下划线/短横线，1-64 字符）"
        }
        if (steps.isEmpty()) return "steps 不能为空"
        if (steps.size > MAX_STEPS) return "steps 最多 $MAX_STEPS 个（当前 ${steps.size}）"
        val ids = HashSet<Int>(steps.size)
        for (step in steps) {
            if (step.id <= 0) return "step id 必须从 1 开始（发现 ${step.id}）"
            if (!ids.add(step.id)) return "step id 重复：${step.id}"
            if (step.title.isBlank()) return "step #${step.id} 缺 title"
            if (step.task.isBlank()) return "step #${step.id} 缺 task（任务正文）"
            if (step.dependsOn.size != step.dependsOn.toSet().size) {
                return "step #${step.id} 的 dependsOn 有重复项"
            }
            step.dependsOn.forEach { dep ->
                if (dep >= step.id) return "step #${step.id} 只能依赖更早的步骤（发现依赖 #$dep）"
                if (dep !in ids) return "step #${step.id} 依赖不存在的步骤 #$dep"
            }
        }
        // id 必须连续 1..n（续跑时"第 i 步"与 UI/旧任务下标一一对应，不连续会让映射出错）。
        for (expected in 1..steps.size) {
            if (expected !in ids) return "step id 必须连续 1..${steps.size}（缺 #$expected）"
        }
        return null
    }

    companion object {
        /** header format 标识（读端据此拒绝别的 JSONL）。 */
        const val FORMAT = "kai-workflow"

        /** 落盘格式版本；**未来只能加字段**，读端遇到更大版本按不兼容处理（只读不续跑）。 */
        const val VERSION = 1

        /** 一次工作流最多几步：与 spawn_agents 的任务上限同量级，避免一次塞爆上下文。 */
        const val MAX_STEPS = 12

        private val RUN_ID_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")
    }
}

enum class WorkflowStepStatus { PENDING, RUNNING, DONE, FAILED, SKIPPED }

/** 单步运行状态（从事件流重放得到；PENDING 是默认值，不落盘）。 */
data class WorkflowStepState(
    val status: WorkflowStepStatus = WorkflowStepStatus.PENDING,
    val summary: String = "",
    val error: String? = null,
    val durationMs: Long = 0L,
)

/** 一次运行的重放结果：spec（来自 header）+ 每步状态 + 是否已结束。 */
data class WorkflowState(
    val spec: WorkflowSpec,
    val steps: Map<Int, WorkflowStepState>,
    val finished: Boolean,
    val ok: Boolean,
) {
    val total: Int get() = spec.steps.size
    val doneCount: Int get() = steps.values.count { it.status == WorkflowStepStatus.DONE }
    val failedCount: Int get() = steps.values.count { it.status == WorkflowStepStatus.FAILED }
    val runningCount: Int get() = steps.values.count { it.status == WorkflowStepStatus.RUNNING }

    /** 已结束：显式 run_finished，或（防御）没有 PENDING/RUNNING 了。 */
    fun isDone(): Boolean = finished || steps.values.none {
        it.status == WorkflowStepStatus.PENDING || it.status == WorkflowStepStatus.RUNNING
    }

    /** 已完成的交接摘要（给续跑的下游步骤复用）；空摘要不算。 */
    fun summaryOf(id: Int): String? =
        steps[id]?.takeIf { it.status == WorkflowStepStatus.DONE }?.summary?.takeIf { it.isNotBlank() }

    fun statusOf(id: Int): WorkflowStepStatus =
        steps[id]?.status ?: WorkflowStepStatus.PENDING
}

/**
 * 续跑计划：哪些步还要跑、哪些已完成交接可复用、哪些因上游失败被跳过。
 *
 * 语义与 DSH 一致：**中断（RUNNING）与未开始（PENDING）会重跑；FAILED 不自动重跑**
 * （避免"上次失败原因还在"时无限重试）；依赖失败步骤的后续一律 SKIPPED。
 */
data class ResumePlan(
    val toRun: List<Int>,
    val reuseSummaries: Map<Int, String>,
    val skipped: List<Int>,
    val nothingToDo: Boolean,
    val message: String,
)

object WorkflowPlan {

    /** 生成稳定可读的 runId：`wf-<毫秒>-<4 位盐>`（纯函数，测试可传固定值）。 */
    fun newRunId(now: Long, salt: Int): String =
        "wf-" + now + "-" + (abs(salt) % 10_000).toString().padStart(4, '0')

    /**
     * 计算续跑计划。
     *
     * @param state 从 journal 重放出的状态（RUNNING = 上次进程中断，按待跑处理）
     */
    fun planResume(state: WorkflowState): ResumePlan {
        val done = LinkedHashMap<Int, String>()
        val failed = LinkedHashSet<Int>()
        val toRun = ArrayList<Int>()
        state.spec.steps.forEach { step ->
            when (state.statusOf(step.id)) {
                WorkflowStepStatus.DONE -> state.summaryOf(step.id)?.let { done[step.id] = it }
                WorkflowStepStatus.FAILED -> failed.add(step.id)
                WorkflowStepStatus.PENDING, WorkflowStepStatus.RUNNING -> toRun.add(step.id)
                WorkflowStepStatus.SKIPPED -> Unit
            }
        }
        // 依赖失败（含传递）的步骤不能跑：跳过并从 toRun 移除。
        val skipped = ArrayList<Int>()
        val blocked = HashSet<Int>(failed)
        val remaining = ArrayList<Int>()
        state.spec.steps.forEach { step ->
            if (step.id !in toRun) return@forEach
            val blockedBy = step.dependsOn.any { it in blocked }
            if (blockedBy) {
                skipped.add(step.id)
                blocked.add(step.id) // 传递：下游也不能跑
            } else {
                remaining.add(step.id)
            }
        }
        val nothingToDo = remaining.isEmpty()
        val message = if (nothingToDo) {
            "这次团队任务已全部结束：完成 ${done.size} 步、失败 ${failed.size} 步" +
                if (skipped.isNotEmpty()) "、跳过 ${skipped.size} 步" else "" +
                "；没有需要续跑的步骤（如要重跑失败的步骤，请重新发起一次 spawn_agents）。"
        } else {
            "还有 ${remaining.size} 步要执行（" +
                remaining.joinToString("、") { "#$it" } + "）；" +
                "已完成 ${done.size} 步的交接会复用，不需要从头重跑" +
                (if (skipped.isNotEmpty()) "；因上游失败会跳过 " + skipped.joinToString("、") { "#$it" } else "") +
                "。"
        }
        return ResumePlan(
            toRun = remaining,
            reuseSummaries = done,
            skipped = skipped,
            nothingToDo = nothingToDo,
            message = message,
        )
    }
}
