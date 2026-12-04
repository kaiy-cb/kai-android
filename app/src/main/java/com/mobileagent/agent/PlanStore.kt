package com.mobileagent.agent

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 计划图里的一步。
 *
 * 与 `todo_write` 的临时清单（纯 UI 展示、进程内存）不同，计划图是**落盘的结构化任务状态**：
 * 每个会话一份，带验收标准与证据，上下文被压缩/进程被杀之后还能读回来继续干活。
 *
 * @param status pending | in_progress | done | failed（[PlanStore.ALL_STATUSES]）
 * @param acceptance 这一步"怎么算真的做完了"（可核对的验收标准，例：构建通过 / 文件里有某段代码）
 * @param owner 谁负责（可选，多代理编排时用；主 Agent 不填也行）
 * @param evidence 真实证据（命令输出 / 路径:行号 / 测试结果）；标 done 时必填
 */
@Serializable
data class PlanStep(
    val id: String,
    val title: String,
    val status: String = "pending",
    val acceptance: String? = null,
    val owner: String? = null,
    val evidence: String? = null,
)

/**
 * 一个会话当前的任务计划（每会话一份，存 `files/plans/conv-<会话id>.json`）。
 *
 * 时间戳用毫秒；[createdAt] 在 create 时写死，[updatedAt] 每次更新步骤都会刷新，
 * 便于以后做「计划停了多久」之类的判断。
 */
@Serializable
data class TaskPlan(
    val conversationId: Long,
    val goal: String,
    val steps: List<PlanStep> = emptyList(),
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
) {
    val doneCount: Int get() = steps.count { it.status == "done" }
    val failedCount: Int get() = steps.count { it.status == "failed" }
    val isFinished: Boolean get() = steps.isNotEmpty() && steps.none { it.status != "done" && it.status != "failed" }
}

/**
 * 计划图的纯逻辑 + 文件持久化。
 *
 * 设计要点：
 * - **不用数据库**：一个会话一个 JSON 文件，读写量小，坏了只影响这一个会话；
 * - **线程安全**：所有文件操作都 `@Synchronized`（object 单锁，读改写不会互相踩）；
 * - **原子写**：先写 `.tmp` 再 move 覆盖，避免进程被杀留下半截 JSON；
 * - **可单测**：`*In(dir: File, ...)` / `*From(dir: File, ...)` 直接吃目录，单测用临时目录即可，
 *   不需要 Android Context（Context 入口只是 `filesDir/plans` 的薄包装）。
 */
object PlanStore {

    /** 存放计划文件的目录名（在 `context.filesDir` 下）。 */
    const val DIR_NAME = "plans"

    /** 渲染/工具输出的硬上限：计划图是给模型看的，不是文档，太长会挤占上下文。 */
    const val MAX_RENDER_CHARS = 4000

    /** 一个计划最多几步（再多就没有"图"的意义了，模型也维护不过来）。 */
    const val MAX_STEPS = 12

    const val STATUS_PENDING = "pending"
    const val STATUS_IN_PROGRESS = "in_progress"
    const val STATUS_DONE = "done"
    const val STATUS_FAILED = "failed"

    val ALL_STATUSES: List<String> = listOf(
        STATUS_PENDING,
        STATUS_IN_PROGRESS,
        STATUS_DONE,
        STATUS_FAILED,
    )

    /** create 时的步骤草稿：只有标题与验收标准，id / status 由 store 生成。 */
    data class StepDraft(
        val title: String,
        val acceptance: String? = null,
    )

    /** [updateStep] 的结果；ok=false 时 [error] 是给模型/用户看的中文原因。 */
    data class UpdateResult(
        val ok: Boolean,
        val plan: TaskPlan? = null,
        val error: String? = null,
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    // ---------- 路径 ----------

    fun dirOf(context: Context): File = File(context.filesDir, DIR_NAME)

    fun fileOf(dir: File, conversationId: Long): File = File(dir, "conv-$conversationId.json")

    fun fileOf(context: Context, conversationId: Long): File =
        fileOf(dirOf(context), conversationId)

    // ---------- Context 入口（App 内使用） ----------

    fun load(context: Context, conversationId: Long): TaskPlan? =
        loadFrom(dirOf(context), conversationId)

    fun save(context: Context, plan: TaskPlan) = saveTo(dirOf(context), plan)

    fun create(
        context: Context,
        conversationId: Long,
        goal: String,
        steps: List<StepDraft>,
    ): TaskPlan = createIn(dirOf(context), conversationId, goal, steps)

    fun updateStep(
        context: Context,
        conversationId: Long,
        id: String,
        status: String,
        evidence: String? = null,
    ): UpdateResult = updateStepIn(dirOf(context), conversationId, id, status, evidence)

    fun clear(context: Context, conversationId: Long) = clearIn(dirOf(context), conversationId)

    // ---------- 纯文件入口（单测 / 无 Context 场景） ----------

    /** 读某会话的计划；文件不存在或 JSON 损坏都返回 null（计划坏了就当没有，不阻断任务）。 */
    @Synchronized
    fun loadFrom(dir: File, conversationId: Long): TaskPlan? = runCatching {
        val file = fileOf(dir, conversationId)
        if (!file.isFile) null else json.decodeFromString<TaskPlan>(file.readText())
    }.getOrNull()

    /** 原样落盘（时间戳/步骤由调用方负责；语义化操作用 [createIn] / [updateStepIn]）。 */
    @Synchronized
    fun saveTo(dir: File, plan: TaskPlan) {
        write(dir, plan)
    }

    /** 新建计划（覆盖该会话原有计划）：步骤 id 依次为 `step-1…step-N`，状态全 pending。 */
    @Synchronized
    fun createIn(
        dir: File,
        conversationId: Long,
        goal: String,
        steps: List<StepDraft>,
    ): TaskPlan {
        val plan = newPlan(conversationId, goal, steps, System.currentTimeMillis())
        write(dir, plan)
        return plan
    }

    /**
     * 更新某一步的状态（可带证据）。
     *
     * 规则（同时也是给模型的契约）：
     * - 会话还没有计划 → 明确报错，让模型先 create；
     * - 未知 status / 未知 id → 明确报错（带上可用 id 列表）；
     * - `done` **必须**带非空 evidence —— 没有证据就是没做完（防止模型自称完成）。
     */
    @Synchronized
    fun updateStepIn(
        dir: File,
        conversationId: Long,
        id: String,
        status: String,
        evidence: String? = null,
    ): UpdateResult {
        val current = loadFrom(dir, conversationId)
            ?: return UpdateResult(ok = false, error = "当前会话还没有计划，先用 action=create 创建计划")
        val normalizedStatus = status.trim().lowercase()
        if (normalizedStatus !in ALL_STATUSES) {
            return UpdateResult(
                ok = false,
                plan = current,
                error = "status 只能是 pending / in_progress / done / failed（收到：$status）",
            )
        }
        val targetId = id.trim()
        val index = current.steps.indexOfFirst { it.id == targetId }
        if (index < 0) {
            val known = current.steps.joinToString("、") { it.id }.ifEmpty { "（无）" }
            return UpdateResult(
                ok = false,
                plan = current,
                error = "计划里没有步骤 id「$targetId」（可用 id：$known）",
            )
        }
        val evidenceTrimmed = evidence?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedStatus == STATUS_DONE && evidenceTrimmed == null) {
            return UpdateResult(
                ok = false,
                plan = current,
                error = "把步骤标记为 done 必须带 evidence（真实证据：命令输出 / 文件路径:行号 / 测试结果），" +
                    "没有证据就保持 in_progress",
            )
        }
        val steps = current.steps.toMutableList()
        steps[index] = current.steps[index].copy(
            status = normalizedStatus,
            evidence = evidenceTrimmed ?: current.steps[index].evidence,
        )
        val updatedPlan = current.copy(steps = steps, updatedAt = System.currentTimeMillis())
        write(dir, updatedPlan)
        return UpdateResult(ok = true, plan = updatedPlan)
    }

    /** 删除某会话的计划文件（会话被删 / 用户清空时用）。 */
    @Synchronized
    fun clearIn(dir: File, conversationId: Long) {
        runCatching { fileOf(dir, conversationId).takeIf { it.isFile }?.delete() }
    }

    /** 纯函数：生成一份新计划（不落盘）。id 由序号生成，因此同一份计划里的 id 稳定可引用。 */
    fun newPlan(
        conversationId: Long,
        goal: String,
        steps: List<StepDraft>,
        now: Long = System.currentTimeMillis(),
    ): TaskPlan {
        val stepsWithIds = steps
            .mapNotNull { draft ->
                val title = draft.title.trim().replace(Regex("\\s+"), " ").take(120)
                if (title.isEmpty()) {
                    null
                } else {
                    PlanStep(
                        id = "placeholder",
                        title = title,
                        status = STATUS_PENDING,
                        acceptance = draft.acceptance?.trim()?.take(200)?.takeIf { it.isNotEmpty() },
                    )
                }
            }
            .take(MAX_STEPS)
            .mapIndexed { index, step -> step.copy(id = "step-${index + 1}") }
        return TaskPlan(
            conversationId = conversationId,
            goal = goal.trim().replace(Regex("\\s+"), " ").take(300),
            steps = stepsWithIds,
            createdAt = now,
            updatedAt = now,
        )
    }

    /**
     * 渲染成给模型/用户看的紧凑文本，**保证不超过 [MAX_RENDER_CHARS]**。
     *
     * 形如：
     * ```
     * 计划：修复登录页
     * 进度：1/3 完成
     * [x] step-1 1. 复现问题
     *    验收：能看到崩溃日志
     *    证据：adb logcat 拿到 FATAL EXCEPTION
     * [>] step-2 2. 定位空指针
     * ```
     */
    fun render(plan: TaskPlan): String {
        val body = buildString {
            append("计划：").append(plan.goal.ifBlank { "（未填写目标）" })
            append("\n进度：").append(plan.doneCount).append('/').append(plan.steps.size).append(" 完成")
            if (plan.failedCount > 0) append("，").append(plan.failedCount).append(" 失败")
            plan.steps.forEachIndexed { index, step ->
                append('\n').append(statusMark(step.status)).append(' ')
                    .append(step.id).append(' ').append(index + 1).append(". ").append(step.title)
                step.acceptance?.takeIf { it.isNotBlank() }?.let { append("\n   验收：").append(it) }
                step.evidence?.takeIf { it.isNotBlank() }?.let { append("\n   证据：").append(it) }
            }
        }
        return clip(body, MAX_RENDER_CHARS)
    }

    /** 状态图标：[ ] 待办 / [>] 进行中 / [x] 完成 / [!] 失败。 */
    fun statusMark(status: String): String = when (status) {
        STATUS_DONE -> "[x]"
        STATUS_IN_PROGRESS -> "[>]"
        STATUS_FAILED -> "[!]"
        else -> "[ ]"
    }

    /** 截到 [max] 字符以内（超了加一行省略说明，保证结果长度 ≤ max）。 */
    fun clip(text: String, max: Int = MAX_RENDER_CHARS): String {
        if (max <= 0) return ""
        if (text.length <= max) return text
        val suffix = "\n…（内容过长已截断）"
        return if (suffix.length >= max) text.take(max) else text.take(max - suffix.length) + suffix
    }

    /** 原子写：先写 tmp 再 move 覆盖；失败时退回直接写（老 Android 存储偶发 rename 失败）。 */
    private fun write(dir: File, plan: TaskPlan) {
        runCatching { if (!dir.isDirectory) dir.mkdirs() }
        val target = fileOf(dir, plan.conversationId)
        val text = json.encodeToString(plan)
        val tmp = File(dir, target.name + ".tmp")
        runCatching {
            tmp.writeText(text)
            java.nio.file.Files.move(
                tmp.toPath(),
                target.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
        }.onFailure {
            runCatching { target.writeText(text) }
            runCatching { tmp.delete() }
        }
    }
}
