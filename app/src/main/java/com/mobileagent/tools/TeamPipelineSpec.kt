package com.mobileagent.tools

import com.mobileagent.agent.AgentRole
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * 确定性团队流水线规划器（步 1，纯逻辑、无 Android 依赖，便于单测）。
 *
 * 背景（用户要求 + AGENTS R11「强制力写进代码」）：现有 `spawn_agents` 的成员数/角色/依赖/验收标准全由模型
 * 自由填写，同一任务两次运行结构可能不同、成本不可预估，弱模型还会 0 派/乱派。这里把**结构**从模型手里拿回代码：
 * 模型只给 `goal`（+研究问题/目标文件/证据），规划器用固定规则生成成员任务。
 *
 * 三个阶段（与设计文档 docs/DESIGN-TEAM-SUPERVISOR-2026-11-05.md 对齐）：
 * - `research`：并行调研（成员数 = 调研问题数，≤3）→ 1 个汇总员（depends_on 全部调研成员）→ 决策摘要；
 * - `draft`：按目标文件分组成 ≤3 个互不重叠的起草任务（草稿仍只进暂存区，由主 Agent apply_draft 落盘）；
 * - `verify`：1 个独立只读验收员，按代码生成的 C1..Cn 逐条 PASS/FAIL + 证据，输出机器可解析的 VERDICT。
 *
 * 约束：**不新增 `AgentRole`/`TeamTaskStatus` 枚举值**（UI 穷举 when + 旧 APK 快照兼容）；
 * pipeline 模式**忽略**模型自己给的 `tasks`（结构由代码决定）；旧 `tasks` 路径行为完全不变。
 */
object TeamPipelineSpec {

    const val STAGE_RESEARCH = "research"
    const val STAGE_DRAFT = "draft"
    const val STAGE_VERIFY = "verify"

    /** 调研成员上限（与并行上限一致）：问题更多就合并给最后一个成员，不静默丢弃。 */
    const val MAX_QUESTIONS = 3
    const val MAX_GOAL_CHARS = 800
    const val MAX_ACCEPTANCE_CHARS = 800
    const val MAX_EVIDENCE_ITEMS = 12
    const val MAX_EVIDENCE_CHARS = 600
    const val MAX_REPORT_SUMMARY_CHARS = 3000

    /** 流水线阶段。 */
    enum class Stage(val raw: String) {
        RESEARCH(STAGE_RESEARCH),
        DRAFT(STAGE_DRAFT),
        VERIFY(STAGE_VERIFY),
        ;

        companion object {
            fun fromRaw(raw: String?): Stage? =
                entries.firstOrNull { it.raw.equals(raw?.trim(), ignoreCase = true) }
        }
    }

    /** 解析后的 pipeline 请求（模型只提供内容，不提供结构）。 */
    data class Request(
        val stage: Stage,
        val goal: String,
        val questions: List<String> = emptyList(),
        val acceptance: String? = null,
        val targetFiles: List<String> = emptyList(),
        val evidence: List<String> = emptyList(),
        val teamName: String? = null,
        val mission: String? = null,
    )

    sealed interface Parsed {
        data class Ok(val request: Request) : Parsed
        data class Error(val message: String) : Parsed
    }

    /**
     * 解析 `spawn_agents(pipeline=...)` 参数；错误信息必须可操作（模型看了就知道怎么改）。
     * 返回 [Parsed.Error] 时调用方应原样作为工具错误返回，不执行任何子代理。
     */
    fun parseRequest(args: JsonObject, maxTasks: Int = 6): Parsed {
        val rawStage = (args["pipeline"] as? JsonPrimitive)?.contentOrNull?.trim()
        val stage = Stage.fromRaw(rawStage) ?: return Parsed.Error(
            "pipeline 只接受 research / draft / verify（收到：${rawStage?.take(40) ?: "空"}）。" +
                "research=并行调研+汇总；draft=并行起草文件；verify=独立只读验收。",
        )
        val goal = string(args, "goal").takeIf { it.isNotEmpty() }
            ?: return Parsed.Error("缺少 goal：写清本次团队任务要达成的目标（≤$MAX_GOAL_CHARS 字）。")
        if (goal.length > MAX_GOAL_CHARS) {
            return Parsed.Error("goal 过长（${goal.length} 字），请压缩到 $MAX_GOAL_CHARS 字内。")
        }
        val teamName = string(args, "team_name").takeIf { it.isNotEmpty() }?.take(40)
        val mission = string(args, "mission").takeIf { it.isNotEmpty() }?.take(400)
        val acceptance = string(args, "acceptance").takeIf { it.isNotEmpty() }?.let {
            if (it.length > MAX_ACCEPTANCE_CHARS) it.take(MAX_ACCEPTANCE_CHARS) else it
        }
        val rawTargets = stringList(args, "target_files")
        val evidence = stringList(args, "evidence")
            .take(MAX_EVIDENCE_ITEMS)
            .map { it.take(MAX_EVIDENCE_CHARS) }

        val targetFiles = ArrayList<String>()
        for (raw in rawTargets) {
            val normalized = SpawnAgentsSpec.normalizeTargetPath(raw)
                ?: return Parsed.Error(
                    "target_files 必须是工作区相对路径（不能绝对路径/盘符/..）：$raw",
                )
            if (normalized !in targetFiles) targetFiles.add(normalized)
        }

        when (stage) {
            Stage.RESEARCH -> {
                if (maxTasks < 1) return Parsed.Error("子代理数量上限为 0，无法运行调研团队。")
            }

            Stage.DRAFT -> {
                if (targetFiles.isEmpty()) {
                    return Parsed.Error("draft 阶段需要 target_files：列出要起草的文件（工作区相对路径，1-6 个）。")
                }
                if (targetFiles.size > SpawnAgentsSpec.MAX_DRAFT_FILES) {
                    return Parsed.Error(
                        "target_files 过多（${targetFiles.size} 个），一次最多 ${SpawnAgentsSpec.MAX_DRAFT_FILES} 个。",
                    )
                }
            }

            Stage.VERIFY -> {
                if (targetFiles.isEmpty() && evidence.isEmpty()) {
                    return Parsed.Error(
                        "verify 阶段需要 target_files 或 evidence 至少一项（否则是空验收）。" +
                            "给出要核对的文件，或主 Agent 已拿到的证据（命令输出/截图路径/构建结果）。",
                    )
                }
            }
        }

        return Parsed.Ok(
            Request(
                stage = stage,
                goal = goal,
                questions = if (stage == Stage.RESEARCH) stringList(args, "questions") else emptyList(),
                acceptance = acceptance,
                targetFiles = targetFiles,
                evidence = evidence,
                teamName = teamName,
                mission = mission,
            ),
        )
    }

    /** 按阶段生成成员任务（结构全部由代码决定；模型给的 tasks 在这里被忽略）。 */
    fun buildTasks(request: Request, maxTasks: Int = 6): List<SpawnAgentsSpec.TaskSpec> {
        val cap = maxTasks.coerceAtLeast(1)
        return when (request.stage) {
            Stage.RESEARCH -> buildResearchTasks(request, cap)
            Stage.DRAFT -> buildDraftTasks(request, cap)
            Stage.VERIFY -> buildVerifyTasks(request)
        }
    }

    /**
     * P1+P2：调研员（1 个问题 1 人，≤3）+ 汇总员（depends_on 全部调研员）。
     * 问题超过 [MAX_QUESTIONS] 时，多出的问题并入最后一个成员的问题文本（报告里能看到，不静默丢弃）。
     */
    fun buildResearchTasks(request: Request, maxTasks: Int = 6): List<SpawnAgentsSpec.TaskSpec> {
        val questions = normalizeQuestions(request.goal, request.questions)
        val memberCount = minOf(questions.size, MAX_QUESTIONS, maxTasks)
        val tasks = ArrayList<SpawnAgentsSpec.TaskSpec>()
        for (i in 0 until memberCount) {
            tasks += SpawnAgentsSpec.TaskSpec(
                title = "调研${i + 1}：" + questions[i].take(28),
                task = buildString {
                    append("只读调研（不要改文件、不要安装/构建）。\n")
                    append("团队目标：").append(request.goal).append('\n')
                    append("你要回答的问题：").append(questions[i]).append('\n')
                    append(
                        "要求：先定位到具体文件/证据再下结论；给路径:行号或命令输出；" +
                            "找不到就说找不到，不要编造；不要重复别人已经覆盖的范围。",
                    )
                },
                acceptance = "输出事实与证据（文件/行号、命令输出或数据）+ 结论 + 不确定项；不含寒暄。",
                mode = SpawnAgentsSpec.MODE_RESEARCH,
                role = AgentRole.RESEARCHER,
                agentName = "调研员" + ('A' + i),
            )
        }
        if (tasks.size < maxTasks) {
            tasks += SpawnAgentsSpec.TaskSpec(
                title = "汇总调研结论",
                task = buildString {
                    append("只读汇总（不要改文件）。\n团队目标：").append(request.goal).append('\n')
                    append(
                        "读上面各调研成员的交接摘要，合并去重、标出冲突与不确定项，" +
                            "输出决策摘要（≤1500 字）：事实 / 方案候选 / 风险 / 待验证 / 实现清单。" +
                            "不要重复整段原文，不要把过程流水账写进来。",
                    )
                },
                acceptance = "决策摘要包含事实、方案候选、风险、待验证、实现清单五部分，且可直接指导实现。",
                mode = SpawnAgentsSpec.MODE_RESEARCH,
                role = AgentRole.RESEARCHER,
                agentName = "汇总员",
                dependsOn = (1..memberCount).toList(),
            )
        }
        return tasks
    }

    /** P3：按目标文件稳定分组成 ≤3 个互不重叠的起草任务（草稿只进暂存区）。 */
    fun buildDraftTasks(request: Request, maxTasks: Int = 6): List<SpawnAgentsSpec.TaskSpec> {
        val files = request.targetFiles
        if (files.isEmpty()) return emptyList()
        val groupCount = minOf(files.size, 3, maxTasks)
        val groups = List(groupCount) { ArrayList<String>() }
        files.forEachIndexed { index, file -> groups[index % groupCount].add(file) }
        return groups.filter { it.isNotEmpty() }.mapIndexed { index, group ->
            SpawnAgentsSpec.TaskSpec(
                title = "起草：" + group.first().substringAfterLast('/').take(28),
                task = buildString {
                    append("起草以下文件（只输出完整内容，**不要**写工作区；总控会 apply_draft 落盘）：\n")
                    group.forEach { append("- ").append(it).append('\n') }
                    append("\n目标：").append(request.goal).append('\n')
                    append("要求：与现有工程风格/接口保持一致；不要省略内容；不要引入新依赖。")
                },
                acceptance = "每个目标文件都给出完整可落盘内容，且符合团队目标。",
                mode = SpawnAgentsSpec.MODE_DRAFT,
                targetFiles = group,
                role = AgentRole.IMPLEMENTER,
                agentName = "实现者" + ('A' + index),
            )
        }
    }

    /** P4：独立只读验收（C1..Cn 由代码生成；逐条 PASS/FAIL + 证据；输出机器可解析 VERDICT）。 */
    fun buildVerifyTasks(request: Request): List<SpawnAgentsSpec.TaskSpec> {
        val criteria = criteria(request)
        val task = buildString {
            append("你是独立验收员：只读，只信证据，**不信任主 Agent 的结论**。\n")
            append("团队目标：").append(request.goal).append('\n')
            append("\n验收标准（逐条给结论）：\n")
            criteria.forEachIndexed { index, criterion ->
                append("C").append(index + 1).append(' ').append(criterion).append('\n')
            }
            if (request.targetFiles.isNotEmpty()) {
                append("\n重点核对文件（只读；用 read_file/search 看实际内容与行号）：\n")
                request.targetFiles.forEach { append("- ").append(it).append('\n') }
            }
            if (request.evidence.isNotEmpty()) {
                append("\n主 Agent 提供的证据（必须逐条核实，不能照抄；与文件不符按 FAIL）：\n")
                request.evidence.forEach { append("- ").append(it).append('\n') }
            }
            append("\n输出格式（必须严格，机器解析）：\n")
            append("VERDICT: PASS 或 FAIL 或 UNVERIFIED\n")
            criteria.forEachIndexed { index, _ ->
                append("C").append(index + 1)
                    .append(" PASS|FAIL 证据: <文件:行号 / 命令输出 / 截图路径 / 实际数字>\n")
            }
            append("没有证据的条目必须给 FAIL 或 UNVERIFIED；禁止只有结论、没有证据的“空口 PASS”。")
        }
        return listOf(
            SpawnAgentsSpec.TaskSpec(
                title = "独立验收",
                task = task,
                acceptance = "逐条 C1..Cn 给 PASS/FAIL + 具体证据，并给一行 VERDICT。",
                mode = SpawnAgentsSpec.MODE_VERIFY,
                targetFiles = request.targetFiles,
                role = AgentRole.VERIFIER,
                agentName = "验收员",
            ),
        )
    }

    /** 验收标准 C1..Cn：优先用调用方给的 acceptance（按行/分号/编号拆分），否则按目标生成兜底三条。 */
    fun criteria(request: Request): List<String> {
        val explicit = request.acceptance?.trim().orEmpty()
        val parsed = splitCriteria(explicit)
        val base = if (parsed.isNotEmpty()) {
            parsed
        } else {
            listOf(
                "交付物存在且可打开/运行（写明实际文件路径或启动方式）",
                "满足团队目标：" + request.goal.take(160),
                "证据可复核（文件路径:行号 / 命令输出 / 截图路径 至少一项）",
            )
        }
        return base.take(6).map { it.take(200) }
    }

    /** 调研问题归一化：空→用 goal；超上限→多出的问题并入最后一个成员。 */
    fun normalizeQuestions(goal: String, raw: List<String>): List<String> {
        val cleaned = raw.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return listOf(goal.take(200))
        if (cleaned.size <= MAX_QUESTIONS) return cleaned
        val head = cleaned.take(MAX_QUESTIONS - 1)
        val merged = cleaned[MAX_QUESTIONS - 1] +
            "；另需一并回答：" + cleaned.drop(MAX_QUESTIONS).joinToString("；")
        return head + merged
    }

    /**
     * 阶段报告（紧凑，**不含 transcript**）：阶段头 + 汇总摘要 + 每人一行统计 + 下一步。
     *
     * 为什么不含 transcript：现状 `renderReport` 把每个成员最多 6000 字符的对话记录塞进主上下文，
     * 2~3 人团队就是几万字符重复计费。pipeline 模式只让主 Agent 读汇总摘要 + 成员统计。
     */
    fun renderStageReport(
        stage: Stage,
        outcomes: List<SpawnAgentsSpec.TaskOutcome>,
        elapsedMs: Long,
        teamName: String? = null,
        mission: String? = null,
        degraded: Boolean = false,
    ): String = buildString {
        val okCount = outcomes.count { it.ok }
        val failed = outcomes.size - okCount
        val promptTokens = outcomes.sumOf { it.promptTokens.toLong() }
        val completionTokens = outcomes.sumOf { it.completionTokens.toLong() }
        append("【").append(stageBanner(stage)).append("】")
        if (!teamName.isNullOrBlank()) append('「').append(teamName.take(40)).append('」')
        append(" · ").append(outcomes.size).append(" 个成员（成功 ").append(okCount)
            .append(" / 失败 ").append(failed).append("）")
        append(" · 用时 ").append(fmtDuration(elapsedMs))
        append(" · 用量 输入 ").append(fmtTokens(promptTokens))
            .append(" / 输出 ").append(fmtTokens(completionTokens)).append(" tokens")
        if (degraded) append(" · 已降级")
        append('\n')
        if (!mission.isNullOrBlank()) append("目标：").append(mission.take(200)).append('\n')

        // 汇总摘要：research 用最后一个成功成员（汇总员）；draft/verify 用各自结论。
        val digest = when (stage) {
            Stage.RESEARCH -> outcomes.lastOrNull { it.ok }?.summary.orEmpty()
            Stage.DRAFT -> outcomes.filter { it.ok }.joinToString("\n") { outcome ->
                "- " + outcome.title + "：草稿已生成（" + outcome.drafts.size + " 个文件）"
            }
            Stage.VERIFY -> outcomes.firstOrNull()?.summary.orEmpty()
        }
        if (digest.isNotBlank()) {
            append("\n## 结论摘要（只读这段，不必重复读全部过程）\n")
            append(digest.trim().take(MAX_REPORT_SUMMARY_CHARS)).append('\n')
        }

        append("\n## 成员统计（过程记录在团队工作台，不回灌主上下文）\n")
        outcomes.forEachIndexed { index, outcome ->
            append("- ").append(index + 1).append(". ").append(outcome.title)
            append(if (outcome.ok) "【完成】" else "【失败】")
            if (outcome.ok) {
                append(" · ").append(outcome.steps).append(" 步 / ").append(outcome.toolCalls).append(" 工具")
                if (outcome.hitStepLimit) append("（达到步数上限）")
                append(" · 输入 ").append(fmtTokens(outcome.promptTokens.toLong()))
                    .append(" / 输出 ").append(fmtTokens(outcome.completionTokens.toLong()))
            } else {
                append(" · 错误：").append((outcome.error ?: "未知错误").take(300))
            }
            append('\n')
        }
        append("\n下一步：").append(nextAction(stage))
    }

    /** 阶段横幅（写死在代码里，减少提示词）。 */
    fun stageBanner(stage: Stage): String = when (stage) {
        Stage.RESEARCH -> "阶段 1-2/4 · 并行调研 → 汇总"
        Stage.DRAFT -> "阶段 3/4 · 并行起草"
        Stage.VERIFY -> "阶段 4/4 · 独立验收"
    }

    /** 阶段完成后的固定下一步（代码写死；不依赖模型自己规划阶段）。 */
    fun nextAction(stage: Stage): String = when (stage) {
        Stage.RESEARCH ->
            "不要重新调研：按汇总结论的「实现清单」自己写/改文件（只有主 Agent 能落盘），" +
                "实现后如属多文件/构建/UI 任务，再调用 spawn_agents(pipeline=\"verify\") 做独立验收。"

        Stage.DRAFT ->
            "用 apply_draft 把草稿落盘，然后自己构建/运行验证；需要独立复核时再调用 " +
                "spawn_agents(pipeline=\"verify\")。"

        Stage.VERIFY ->
            "VERDICT=PASS 才可宣称验收通过；FAIL 就按条目修复后重新 verify（最多 2 次）；" +
                "UNVERIFIED / 无 VERDICT 行必须如实告诉用户哪些项没验证。"
    }

    // ── 内部工具 ────────────────────────────────────────────────────────────

    private fun string(args: JsonObject, key: String): String =
        ((args[key] as? JsonPrimitive)?.contentOrNull ?: "").trim()

    private fun stringList(args: JsonObject, key: String): List<String> =
        (args[key] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()

    private fun splitCriteria(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        val lines = raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size > 1) {
            return lines.map { stripCriteriaPrefix(it) }.filter { it.isNotEmpty() }
        }
        return raw.split('；', ';').map { stripCriteriaPrefix(it.trim()) }.filter { it.isNotEmpty() }
    }

    private fun stripCriteriaPrefix(line: String): String =
        line.replace(Regex("^\\s*(\\d+[.)、]|[-*]|[Cc]\\d+[:：]?)\\s*"), "").trim()

    private fun fmtDuration(ms: Long): String =
        if (ms < 60_000) String.format(java.util.Locale.US, "%.1fs", ms / 1000.0)
        else String.format(java.util.Locale.US, "%dmin%ds", ms / 60_000, (ms % 60_000) / 1000)

    private fun fmtTokens(n: Long): String =
        if (n < 1000) n.toString() else String.format(java.util.Locale.US, "%.1fk", n / 1000.0)
}
