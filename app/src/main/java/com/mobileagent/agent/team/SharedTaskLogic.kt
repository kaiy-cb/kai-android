package com.mobileagent.agent.team

import kotlinx.serialization.Serializable

/**
 * 团队共享任务板：**模型 + 纯逻辑**（P1.3，参考 DeepSeek Harness `packages/team/agent-team` 的
 * `TeamTaskSnapshot` / `TeamTaskView` 设计，MIT；只参考设计思想，未抄实现代码；
 * 设计来源见 DeepSeek Harness 的 agent-team 子系统文档（思路参考，按 KAI 场景重写）。
 *
 * 为什么需要它：KAI 的子代理/团队成员会并行干活，必须有一块**共享的**任务板回答三件事——
 * 谁在做什么（status/owner）、谁被谁阻塞（blockedBy 有向无环图）、谁和谁会改到同一片文件
 * （writeScopes 提示性重叠）。模型看到的是 [SharedTaskView]（带 ready 与冲突提示的派生视图），
 * 持久化的只有 [SharedTask] 快照。
 *
 * 关键语义（写测试/接 store 时别写错）：
 * 1. **CAS（compare-and-set）**：`revision` 每次成功变更 +1，创建时为 1；变更必须带
 *    `expectedRevision == 当前 revision`，否则拒绝并提示重新读取。这样两个成员同时改同一任务时
 *    不会互相覆盖（失败方拿到"版本冲突"，重读后再改）。
 * 2. **失败绝不改快照**：本文件所有函数都是纯函数——输入 Map 只读，被拒绝时返回
 *    [SharedTaskLogic.UpdateResult.Rejected] / [SharedTaskLogic.CreateResult.Rejected]，由调用方
 *    （store）决定是否落盘。没有"半提交"。
 * 3. **DAG 不变量**：blockedBy 只能指向**已存在且未删除**的任务，且整张图必须无环（EDIT 时做 DFS
 *    检环，含间接环）；仍被其它非删除任务依赖的任务不能被 DELETE。
 * 4. **ready 是派生值**：`status == PENDING` 且 blockedBy 全部 COMPLETED 才 ready；它不是持久字段，
 *    不随快照落盘（避免"谁忘了同步 ready 标志"这类第二事实源）。
 * 5. **writeScopes 只是提示，不是锁**：规范化后按 '/' 分段做前缀比较（`a` 与 `a/b` 重叠；
 *    `ab` 与 `a` 不重叠），重叠时在视图里给**双方**提示，但绝不阻止并发写入。
 * 6. **DELETED 是墓碑**：保留 id/revision 供回放与审计（id 不复用），但不进列表、不算依赖、
 *    不能被编辑/认领。
 *
 * 纯逻辑：不依赖 Android、不做 IO、不取时钟（时间戳由调用方给）；持久化在 [TeamBoardLog]。
 *
 * 调用示例（Lead 接 store/工具时照这个用）：
 * ```
 * when (val r = SharedTaskLogic.create(tasks, SharedTaskLogic.CreateRequest(subject = "写测试"))) {
 *     is SharedTaskLogic.CreateResult.Ok -> log.appendTask(convId, r.task, created = true)
 *     is SharedTaskLogic.CreateResult.Rejected -> r.message // 直接作为工具错误文案给模型
 * }
 * ```
 */
@Serializable
enum class SharedTaskStatus {
    PENDING,
    IN_PROGRESS,
    COMPLETED,
    DELETED;

    /** 中文展示名（工具结果/提示词共用，避免各处再写一套 when）。 */
    val label: String
        get() = when (this) {
            PENDING -> "待开始"
            IN_PROGRESS -> "进行中"
            COMPLETED -> "已完成"
            DELETED -> "已删除"
        }
}

/**
 * 任务快照（每次成功变更写一条完整快照事件，见 [TeamBoardLog]）。
 *
 * 字段顺序与 DSH `TeamTaskSnapshot` 对齐；[owner] 用 subagent 名字而不是内部 SessionId，是因为
 * 工具/提示词里展示的、模型能引用的是名字（内部 id 属于不暴露给用户的实现细节）。
 */
@Serializable
data class SharedTask(
    /** 任务板内唯一 id：创建时 = 现有最大 id + 1（从 1 开始），墓碑也占 id、不复用。 */
    val id: Int,
    /** CAS 版本：创建时为 1，每次成功变更 +1；失败不变。 */
    val revision: Int = 1,
    val subject: String,
    val description: String = "",
    val status: SharedTaskStatus = SharedTaskStatus.PENDING,
    /** 负责人；PENDING 时为 null（CLAIM 写入，RELEASE/REOPEN 清空）。 */
    val owner: String? = null,
    /** 依赖的任务 id：全部 COMPLETED 后当前任务才可 CLAIM。必须无环、指向未删除任务。 */
    val blockedBy: List<Int> = emptyList(),
    /** 规范化后的提示性写入范围（工作区相对路径、'/' 分段；相等或前缀重叠会互相提示）。 */
    val writeScopes: List<String> = emptyList(),
)

/**
 * 给模型/UI 的任务视图：持久快照 + 两个**派生**事实。
 * ready 与 writeScopeWarnings 不进 JSON（持久化只有 [SharedTask]），避免第二事实源。
 */
data class SharedTaskView(
    val task: SharedTask,
    /** PENDING 且 blockedBy 全部 COMPLETED（没有依赖 → ready）。 */
    val ready: Boolean,
    /** 与其它非删除任务写范围重叠的提示，文案含对方任务 id，例如 `与 #2 的写范围重叠：src/app`。 */
    val writeScopeWarnings: List<String>,
)

/**
 * 团队邮箱的一封消息（P1.3 邮箱/收件箱的最小持久化形态）。
 *
 * [at] 由调用方取时钟（纯逻辑层不取时间，方便测试）；[to] 为 null 表示广播给全体成员。
 */
@Serializable
data class TeamMail(
    val id: Int,
    val from: String,
    val to: String? = null,
    val text: String,
    val at: Long,
)

/**
 * 任务板纯逻辑入口（无 IO、无 Android 依赖；异常不抛给调用方，全部走 Rejected 文案）。
 *
 * 请求/结果类型嵌套在内部：它们只服务本文件的 `create` / `update`，`SharedTask` 等持久化模型
 * 才是跨模块共享的类型（保持顶层）。
 */
object SharedTaskLogic {

    /** 任务板容量上限（只数**非删除**任务：墓碑不该永久占坑把板子锁死）。 */
    const val MAX_TASKS = 64

    const val MAX_SUBJECT = 200
    const val MAX_DESCRIPTION = 2_000

    /** 单个任务最多 8 条写范围；单条规范化后最多 120 字符。 */
    const val MAX_SCOPES = 8
    const val MAX_SCOPE_LEN = 120

    /** 单封邮箱文本上限（trim 后 2000 字符，超出拒绝而不是静默截断）。 */
    const val MAX_MAIL_TEXT = 2_000

    // ---------- 请求/结果 ----------

    /** 创建任务请求；[blockedBy] / [writeScopes] 缺省为空（DSH 的 createTask 语义）。 */
    data class CreateRequest(
        val subject: String,
        val description: String = "",
        val blockedBy: List<Int> = emptyList(),
        val writeScopes: List<String> = emptyList(),
    )

    sealed interface CreateResult {
        data class Ok(val task: SharedTask) : CreateResult
        data class Rejected(val message: String) : CreateResult
    }

    /** 任务状态迁移动作；每次成功迁移 revision +1。 */
    enum class UpdateAction { CLAIM, RELEASE, COMPLETE, REOPEN, DELETE, EDIT }

    /**
     * 变更请求。`expectedRevision` 是 CAS 前置条件（必须等于当前 revision）。
     * [owner] 只用于 CLAIM；[subject]/[description]/[blockedBy]/[writeScopes] 只用于 EDIT
     * （null = 这个字段不改）。EDIT 至少要给一个字段，否则拒绝（不做无意义的 revision 递增）。
     */
    data class UpdateRequest(
        val id: Int,
        val expectedRevision: Int,
        val action: UpdateAction,
        val subject: String? = null,
        val description: String? = null,
        val owner: String? = null,
        val blockedBy: List<Int>? = null,
        val writeScopes: List<String>? = null,
    )

    sealed interface UpdateResult {
        data class Ok(val task: SharedTask) : UpdateResult
        data class Rejected(val message: String) : UpdateResult
    }

    // ---------- create ----------

    /**
     * 新建一个 PENDING、无 owner 的任务（revision = 1）。
     *
     * 校验顺序按"模型最容易搞错的点"排：文本 → 容量 → 依赖 → 写范围；任一项失败立即 Rejected，
     * 不产生部分结果（S11：失败语义由公共 API 统一给出，消费方不用猜）。
     */
    fun create(tasks: Map<Int, SharedTask>, req: CreateRequest): CreateResult {
        val subject = req.subject.trim()
        if (subject.isEmpty()) {
            return CreateResult.Rejected("subject 不能为空：请用一句话写清要做的事")
        }
        if (subject.length > MAX_SUBJECT) {
            return CreateResult.Rejected("subject 过长（最多 $MAX_SUBJECT 字符，当前 ${subject.length} 字符）")
        }
        if (req.description.length > MAX_DESCRIPTION) {
            return CreateResult.Rejected(
                "description 过长（最多 $MAX_DESCRIPTION 字符，当前 ${req.description.length} 字符）",
            )
        }
        val liveCount = tasks.values.count { it.status != SharedTaskStatus.DELETED }
        if (liveCount >= MAX_TASKS) {
            return CreateResult.Rejected(
                "任务数已达上限 $MAX_TASKS：先完成或删除不再需要的任务，再建新任务",
            )
        }
        val blockedBy = req.blockedBy.distinct()
        blockedByError(tasks, blockedBy)?.let { return CreateResult.Rejected(it) }
        val scopes = normalizeWriteScopes(req.writeScopes)
        scopes.error?.let { return CreateResult.Rejected(it) }

        val id = (tasks.keys.maxOrNull() ?: 0) + 1
        return CreateResult.Ok(
            SharedTask(
                id = id,
                subject = subject,
                description = req.description,
                blockedBy = blockedBy,
                writeScopes = scopes.scopes,
            ),
        )
    }

    // ---------- update ----------

    /**
     * 按 CAS 执行一次状态迁移（[UpdateAction]），成功返回 revision +1 的新快照。
     *
     * 拒绝时**绝不修改**输入（调用方 Map 不会被悄悄改掉，也不会有半提交）；
     * CAS 冲突文案是固定的（Lead/store 的测试与工具文案依赖它，改之前先对齐）：
     * `版本冲突：任务 #<id> 当前 revision=<n>（请先 list/get 重新读取后再改）`。
     */
    fun update(tasks: Map<Int, SharedTask>, req: UpdateRequest): UpdateResult {
        val current = tasks[req.id]
            ?: return UpdateResult.Rejected("任务不存在：#${req.id}（先 list 看现有任务）")
        if (current.revision != req.expectedRevision) {
            return UpdateResult.Rejected(
                "版本冲突：任务 #${current.id} 当前 revision=${current.revision}" +
                    "（请先 list/get 重新读取后再改）",
            )
        }
        return when (req.action) {
            UpdateAction.CLAIM -> claim(tasks, current, req)
            UpdateAction.RELEASE -> release(current)
            UpdateAction.COMPLETE -> complete(current)
            UpdateAction.REOPEN -> reopen(current)
            UpdateAction.DELETE -> delete(tasks, current)
            UpdateAction.EDIT -> edit(tasks, current, req)
        }
    }

    /**
     * CLAIM：PENDING + 依赖全部 COMPLETED + 有 owner → IN_PROGRESS/owner。revision +1。
     *
     * 为什么必须先检查依赖：blockedBy 的意义就是"依赖没完成前别认领"，否则 DAG 形同虚设；
     * 拒绝时把未完成的依赖 id 列出来，模型下一次调用就知道该等谁。
     */
    private fun claim(
        tasks: Map<Int, SharedTask>,
        current: SharedTask,
        req: UpdateRequest,
    ): UpdateResult {
        if (current.status != SharedTaskStatus.PENDING) {
            return UpdateResult.Rejected(
                "只有待开始的任务可以 CLAIM（任务 #${current.id} 当前状态：${current.status.label}）",
            )
        }
        val blockers = blockingIds(tasks, current)
        if (blockers.isNotEmpty()) {
            val detail = blockers.joinToString("、") { "#$it(${statusText(tasks, it)})" }
            return UpdateResult.Rejected(
                "任务 #${current.id} 依赖未完成：$detail；等它们 COMPLETED 后再 CLAIM",
            )
        }
        val owner = req.owner?.trim().orEmpty()
        if (owner.isEmpty()) {
            return UpdateResult.Rejected("CLAIM 需要 owner：写明由谁（哪个成员）负责这个任务")
        }
        return UpdateResult.Ok(
            current.copy(
                revision = current.revision + 1,
                status = SharedTaskStatus.IN_PROGRESS,
                owner = owner,
            ),
        )
    }

    /** RELEASE：IN_PROGRESS → PENDING、owner 清空（把任务交还任务板）。 */
    private fun release(current: SharedTask): UpdateResult {
        if (current.status != SharedTaskStatus.IN_PROGRESS) {
            return UpdateResult.Rejected(
                "只有进行中的任务可以 RELEASE（任务 #${current.id} 当前状态：${current.status.label}）",
            )
        }
        return UpdateResult.Ok(
            current.copy(
                revision = current.revision + 1,
                status = SharedTaskStatus.PENDING,
                owner = null,
            ),
        )
    }

    /**
     * COMPLETE：PENDING / IN_PROGRESS → COMPLETED（满足依赖）。
     * 保留 owner：完成记录里"谁做完的"是有用信息（RELEASE/REOPEN 才清空）。
     */
    private fun complete(current: SharedTask): UpdateResult {
        if (current.status != SharedTaskStatus.PENDING &&
            current.status != SharedTaskStatus.IN_PROGRESS
        ) {
            return UpdateResult.Rejected(
                "只有待开始/进行中的任务可以 COMPLETE（任务 #${current.id} 当前状态：${current.status.label}）",
            )
        }
        return UpdateResult.Ok(
            current.copy(revision = current.revision + 1, status = SharedTaskStatus.COMPLETED),
        )
    }

    /** REOPEN：COMPLETED → PENDING、owner 清空（没做完/验收不过时重开）。 */
    private fun reopen(current: SharedTask): UpdateResult {
        if (current.status != SharedTaskStatus.COMPLETED) {
            return UpdateResult.Rejected(
                "只有已完成的任务可以 REOPEN（任务 #${current.id} 当前状态：${current.status.label}）",
            )
        }
        return UpdateResult.Ok(
            current.copy(
                revision = current.revision + 1,
                status = SharedTaskStatus.PENDING,
                owner = null,
            ),
        )
    }

    /**
     * DELETE：任意非 DELETED → DELETED（墓碑）。
     *
     * 仍被其它**非删除**任务 blockedBy 引用时拒绝：删掉依赖会让那些任务永远 ready 不了
     * （blockedBy 指向墓碑），必须先改依赖或先删依赖方。拒绝文案要带上依赖方 id，方便一次改完。
     */
    private fun delete(tasks: Map<Int, SharedTask>, current: SharedTask): UpdateResult {
        if (current.status == SharedTaskStatus.DELETED) {
            return UpdateResult.Rejected("任务 #${current.id} 已删除（墓碑不能重复删除）")
        }
        val dependents = tasks.values
            .asSequence()
            .filter { it.status != SharedTaskStatus.DELETED && it.id != current.id && current.id in it.blockedBy }
            .map { it.id }
            .sorted()
            .toList()
        if (dependents.isNotEmpty()) {
            return UpdateResult.Rejected(
                "任务 #${current.id} 仍被其它任务依赖，不能删除：依赖它的任务 " +
                    dependents.joinToString("、") { "#$it" } +
                    "（先改它们的 blockedBy，或先删它们）",
            )
        }
        return UpdateResult.Ok(
            current.copy(revision = current.revision + 1, status = SharedTaskStatus.DELETED),
        )
    }

    /**
     * EDIT：只改显式给出的字段（subject/description/blockedBy/writeScopes），revision +1。
     *
     * 改 blockedBy 要重新做一遍「存在且未删除」+「DFS 无环（含间接环）」校验：DAG 不变量是
     * 任务板正确性的地基，任何入口都不能绕过。所有字段先全部校验、再一次性 copy，
     * 避免"改了一半被拒"。
     */
    private fun edit(
        tasks: Map<Int, SharedTask>,
        current: SharedTask,
        req: UpdateRequest,
    ): UpdateResult {
        if (current.status == SharedTaskStatus.DELETED) {
            return UpdateResult.Rejected("任务 #${current.id} 已删除，不能编辑")
        }
        val hasAnyField = req.subject != null || req.description != null ||
            req.blockedBy != null || req.writeScopes != null
        if (!hasAnyField) {
            return UpdateResult.Rejected(
                "EDIT 没有提供要改的字段：subject/description/blockedBy/writeScopes 至少给一个",
            )
        }

        var next = current

        req.subject?.let { raw ->
            val subject = raw.trim()
            if (subject.isEmpty()) {
                return UpdateResult.Rejected("subject 不能为空：请用一句话写清要做的事")
            }
            if (subject.length > MAX_SUBJECT) {
                return UpdateResult.Rejected(
                    "subject 过长（最多 $MAX_SUBJECT 字符，当前 ${subject.length} 字符）",
                )
            }
            next = next.copy(subject = subject)
        }

        req.description?.let { description ->
            if (description.length > MAX_DESCRIPTION) {
                return UpdateResult.Rejected(
                    "description 过长（最多 $MAX_DESCRIPTION 字符，当前 ${description.length} 字符）",
                )
            }
            next = next.copy(description = description)
        }

        req.blockedBy?.let { raw ->
            val blockedBy = raw.distinct()
            blockedByError(tasks, blockedBy)?.let { return UpdateResult.Rejected(it) }
            val cycle = findCycle(tasks, current.id, blockedBy)
            if (cycle != null) {
                return UpdateResult.Rejected(
                    "blockedBy 会形成依赖环：${cycle.joinToString(" → ") { "#$it" }}" +
                        "（拒绝写入；任务板必须保持无环，先改掉其中一条依赖）",
                )
            }
            next = next.copy(blockedBy = blockedBy)
        }

        req.writeScopes?.let { raw ->
            val scopes = normalizeWriteScopes(raw)
            scopes.error?.let { return UpdateResult.Rejected(it) }
            next = next.copy(writeScopes = scopes.scopes)
        }

        return UpdateResult.Ok(next.copy(revision = current.revision + 1))
    }

    // ---------- 读视图 ----------

    /** 列表视图：按 id 升序、不含 DELETED；ready 与写范围重叠提示都是现算的派生值。 */
    fun views(tasks: Map<Int, SharedTask>): List<SharedTaskView> {
        val live = tasks.values
            .filter { it.status != SharedTaskStatus.DELETED }
            .sortedBy { it.id }
        return live.map { viewOf(tasks, live, it) }
    }

    /**
     * 单任务视图；任务不存在**或已删除**返回 null（墓碑不进入工具/模型可见层）。
     *
     * 为什么删除后返回 null：任务板对模型只呈现"活着"的任务（墓碑只用于回放审计与 id 不复用，
     * 见 [TeamBoardLog]）；工具层据此回"任务不存在（或已删除）"，避免模型对墓碑继续操作。
     */
    fun get(tasks: Map<Int, SharedTask>, id: Int): SharedTaskView? {
        val task = tasks[id] ?: return null
        if (task.status == SharedTaskStatus.DELETED) return null
        val live = tasks.values
            .filter { it.status != SharedTaskStatus.DELETED }
            .sortedBy { it.id }
        return viewOf(tasks, live, task)
    }

    /** 邮箱文本规范化：trim 后非空且 ≤ [MAX_MAIL_TEXT] 才合法（否则 null，由调用方给错误文案）。 */
    fun normalizeMailText(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.length > MAX_MAIL_TEXT) return null
        return trimmed
    }

    /** 下一封邮箱 id（空列表 → 1；与任务一样单调递增、删除不复用）。 */
    fun nextMailId(mails: List<TeamMail>): Int = (mails.maxOfOrNull { it.id } ?: 0) + 1

    // ---------- 内部：派生事实 ----------

    private fun viewOf(
        tasks: Map<Int, SharedTask>,
        live: List<SharedTask>,
        task: SharedTask,
    ): SharedTaskView {
        // ready 是派生事实：只看"当前状态 PENDING + 依赖全部 COMPLETED"；依赖缺失按未完成处理（保守）。
        val ready = task.status == SharedTaskStatus.PENDING &&
            task.blockedBy.all { tasks[it]?.status == SharedTaskStatus.COMPLETED }
        val warnings = live.asSequence()
            .filter { it.id != task.id }
            .mapNotNull { other ->
                firstOverlappingScope(task.writeScopes, other.writeScopes)?.let { overlap ->
                    "与 #${other.id} 的写范围重叠：$overlap"
                }
            }
            .toList()
        return SharedTaskView(task = task, ready = ready, writeScopeWarnings = warnings)
    }

    /** 未完成的依赖 id（含"依赖指向不存在的任务"这种防御场景，按未完成算）。 */
    private fun blockingIds(tasks: Map<Int, SharedTask>, task: SharedTask): List<Int> =
        task.blockedBy.distinct().filter { tasks[it]?.status != SharedTaskStatus.COMPLETED }

    private fun statusText(tasks: Map<Int, SharedTask>, id: Int): String =
        tasks[id]?.status?.label ?: "不存在"

    // ---------- 内部：校验 ----------

    /** blockedBy 的「必须存在且未删除」校验；返回 null = 合法。 */
    private fun blockedByError(tasks: Map<Int, SharedTask>, ids: List<Int>): String? {
        if (ids.isEmpty()) return null
        val missing = ids.filter { it !in tasks }
        if (missing.isNotEmpty()) {
            return "blockedBy 引用了不存在的任务：" + missing.joinToString("、") { "#$it" }
        }
        val deleted = ids.filter { tasks[it]?.status == SharedTaskStatus.DELETED }
        if (deleted.isNotEmpty()) {
            return "blockedBy 引用了已删除的任务：" + deleted.joinToString("、") { "#$it" }
        }
        return null
    }

    /** 写范围规范化结果：成功给 [scopes]，失败给 [error]（二选一，绝不同时有值）。 */
    private data class ScopesOutcome(
        val scopes: List<String> = emptyList(),
        val error: String? = null,
    )

    /**
     * 规范化 writeScopes：trim → 去空 → 反斜杠转 '/' → 去掉 './' 与空段 → 去重（保序）。
     * 拒绝：绝对路径（`/`、`~`、`X:`）、含 `..` 段、单条超长、超过 [MAX_SCOPES] 条。
     *
     * 为什么禁止绝对路径/`..`：writeScopes 是"工作区相对路径"，绝对路径或越界路径会让
     * 重叠提示失去意义（甚至把团队注意力引到工作区外），在入口直接拒绝比事后解释便宜。
     */
    private fun normalizeWriteScopes(raw: List<String>): ScopesOutcome {
        val result = LinkedHashSet<String>()
        for (item in raw) {
            val trimmed = item.trim()
            if (trimmed.isEmpty()) continue
            if (isAbsoluteScope(trimmed)) {
                return ScopesOutcome(error = "writeScopes 不允许绝对路径：$trimmed")
            }
            val canonical = canonicalScope(trimmed)
            if (canonical.isEmpty()) continue
            if (canonical.split('/').any { it == ".." }) {
                return ScopesOutcome(error = "writeScopes 不允许包含 '..'：$trimmed")
            }
            if (canonical.length > MAX_SCOPE_LEN) {
                return ScopesOutcome(
                    error = "writeScope 过长（最多 $MAX_SCOPE_LEN 字符）：${canonical.take(40)}…",
                )
            }
            result += canonical
        }
        if (result.size > MAX_SCOPES) {
            return ScopesOutcome(error = "writeScopes 最多 $MAX_SCOPES 条（当前 ${result.size} 条）")
        }
        return ScopesOutcome(scopes = result.toList())
    }

    private fun isAbsoluteScope(raw: String): Boolean {
        val s = raw.trim().replace('\\', '/')
        if (s.startsWith("/") || s.startsWith("~")) return true
        // Windows 盘符形式（`C:/x`、`C:foo`）一律按绝对路径处理：团队写范围只接受工作区相对路径。
        return s.length >= 2 && s[1] == ':' && s[0].isLetter()
    }

    /** 规范形：`./a//b/` → `a/b`；`..` 段**保留**（由调用方拒绝，不能在这里悄悄解析掉）。 */
    private fun canonicalScope(raw: String): String {
        var s = raw.trim().replace('\\', '/')
        while (s.contains("//")) s = s.replace("//", "/")
        s = s.trimEnd('/')
        while (s.startsWith("./")) s = s.substring(2)
        if (s == ".") return ""
        return s.split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")
    }

    /**
     * DFS 检环：把 [editedId] 的 blockedBy 换成 [newBlockedBy] 后，从它出发沿依赖边走，
     * 走回自己就是环。返回环路径（如 `[1, 2, 1]`），无环返回 null。
     *
     * 只需从被编辑的任务出发：其它边没变、之前已无环，新环必然经过被编辑的任务。
     */
    private fun findCycle(
        tasks: Map<Int, SharedTask>,
        editedId: Int,
        newBlockedBy: List<Int>,
    ): List<Int>? {
        val path = ArrayList<Int>()
        fun visit(node: Int): List<Int>? {
            path += node
            val deps = if (node == editedId) newBlockedBy else tasks[node]?.blockedBy.orEmpty()
            for (dep in deps) {
                if (dep == editedId) {
                    path += dep
                    return path.toList()
                }
                if (dep !in tasks) continue
                // 防御：万一输入里已有环，不能递归到栈溢出（正常调用走不到这里）。
                if (dep in path) continue
                visit(dep)?.let { return it }
            }
            path.removeAt(path.lastIndex)
            return null
        }
        return visit(editedId)
    }

    // ---------- 内部：写范围重叠（提示性，按 '/' 分段前缀） ----------

    /**
     * 写范围重叠判定：规范化后**相等**或按 '/' 分段**前缀**关系算重叠。
     * 例：`a` 与 `a/b` 重叠（同一棵子树）；`ab` 与 `a` 不重叠（分段后首段就不同）。
     */
    private fun scopesOverlap(a: String, b: String): Boolean {
        val sa = scopeSegments(a)
        val sb = scopeSegments(b)
        if (sa.isEmpty() || sb.isEmpty()) return false
        val common = minOf(sa.size, sb.size)
        for (i in 0 until common) {
            if (sa[i] != sb[i]) return false
        }
        return true
    }

    private fun scopeSegments(scope: String): List<String> =
        scope.replace('\\', '/').trim().trim('/')
            .split('/')
            .filter { it.isNotEmpty() }

    /** 返回对方（[theirs]）里与 [mine] 第一条重叠的范围，用于提示文案展示；没有返回 null。 */
    private fun firstOverlappingScope(mine: List<String>, theirs: List<String>): String? {
        for (a in mine) {
            for (b in theirs) {
                if (scopesOverlap(a, b)) return b
            }
        }
        return null
    }
}
