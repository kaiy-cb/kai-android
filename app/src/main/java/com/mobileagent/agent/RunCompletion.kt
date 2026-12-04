package com.mobileagent.agent

/**
 * 完成判定与半成品治理（2026-11-10）。
 *
 * 目标：**不许把半成品伪装成完成**。只有同时满足下面三条才算「完成」：
 * 1. 计划图没有未收口步骤（pending/in_progress；failed/blocked 必须带原因）；
 * 2. 本轮建过的 todo 没有 pending/in_progress；
 * 3. 本轮有写入类动作时，必须留下**强验收**（accept_check 通过 / 构建或测试命令 exit 0 /
 *    browser_assert 通过 / ui_diff 明确一致）——read_file、list_dir、截图预览之类弱证据不算。
 *
 * 纯逻辑放在这里（不依赖 Android），AgentLoop 只做接线；单测见 RunCompletionTest。
 */
object RunCompletionGate {

    /** 续跑提示：客户端把「未完成」落成持久 NOTICE 时统一带上这句。 */
    const val RESUME_HINT = "发送「继续」可续跑。"

    data class Verdict(
        val planOpen: Int = 0,
        val todoOpen: Int = 0,
        val missingStrongAcceptance: Boolean = false,
    ) {
        val incomplete: Boolean
            get() = planOpen > 0 || todoOpen > 0 || missingStrongAcceptance

        /** 给用户看的持久 NOTICE 正文（不暴露内部机制，只讲结果与下一步）。 */
        fun notice(): String {
            if (!incomplete) return "本轮已完成。"
            val parts = ArrayList<String>(3)
            if (planOpen > 0) parts += "计划还有 $planOpen 步未完成"
            if (todoOpen > 0) parts += "待办还有 $todoOpen 项未完成"
            if (missingStrongAcceptance) {
                parts += "有改动但缺少可核验的验收（验收检查通过 / 构建或测试成功 / 网页断言通过 / 界面对比一致）"
            }
            return "本轮未完成：" + parts.joinToString("；") + "。" + RESUME_HINT
        }
    }

    fun evaluate(
        planOpen: Int,
        todoOpen: Int,
        mutated: Boolean,
        strongVerified: Boolean,
    ): Verdict = Verdict(
        planOpen = planOpen.coerceAtLeast(0),
        todoOpen = todoOpen.coerceAtLeast(0),
        missingStrongAcceptance = mutated && !strongVerified,
    )

    /**
     * 计划图里仍然"没做完"的步骤数。
     *
     * [PlanStore] 只允许 pending/in_progress/done/failed 四种状态；但历史数据里可能残留
     * blocked（或被工具直接写坏的状态），这里按"未收口"处理。failed/blocked 必须写原因
     * （PlanStep.evidence）才算真正放行 —— 否则就是一句"失败了"糊弄过去。
     */
    fun planOpenCount(steps: List<PlanStep>): Int = steps.count { isPlanStepOpen(it) }

    /** 单个计划步骤是否仍未收口（failed/blocked 必须带原因才算收口）。 */
    fun isPlanStepOpen(step: PlanStep): Boolean = when (step.status) {
        PlanStore.STATUS_DONE -> false
        PlanStore.STATUS_FAILED, "blocked" -> step.evidence.isNullOrBlank()
        else -> true
    }

    /** 本轮建过的 todo 里还没做完的条目数（status != done）。 */
    fun todoOpenCount(items: List<TodoItem>): Int = items.count { it.status != "done" }

    /**
     * 删除未完成 todo 的确认检查：返回被"悄悄删掉"的未完成条目文案。
     * 只有模型显式带 confirm_delete=true 才允许删除（复用 todo_write 的入参确认机制）。
     */
    fun removedOpenTodos(previous: List<TodoItem>, updated: List<TodoItem>): List<String> {
        if (previous.isEmpty()) return emptyList()
        val kept = updated.map { it.text.trim() }.toSet()
        return previous.filter { it.status != "done" && it.text.trim() !in kept }.map { it.text }
    }

    /** todo 闸门打回话术（不落库正文以外的内部机制）。 */
    fun todoGateMessage(open: Int, removed: List<String>): String {
        val head = if (removed.isNotEmpty()) {
            "【客户端·Todo】检测到删除了未完成的待办：" + removed.take(3).joinToString("；") +
                "。删除未完成事项需要确认：确需删除请重新提交清单并带 confirm_delete=true；否则把它加回清单。"
        } else {
            "【客户端·Todo】任务清单还有 $open 项未完成（pending/in_progress）。"
        }
        return head + " 完成它们（或如实标成 done）之后再收口；不要只在回答里说做完了。"
    }
}

/**
 * 构建/分析类任务的云端 preflight（2026-11-10 用户拍板）：
 * 云端开关开启时，第一步先让模型用 cloud_env 查实时能力；有对应能力直接 cloud_run，
 * 不先在本机装整套工具链。只注入一次（prepareStepTools 的 step==1 分支）。
 */
object CloudPreflight {

    private val BUILD_WORDS = listOf(
        "构建", "编译", "打包", "build", "compile", "gradle", "assemble", "cmake", "ndk-build", "aab",
    )

    private val ANALYSIS_WORDS = listOf("分析", "逆向", "反编译", "审计", "检查", "拆解", "研究")

    private val ANALYSIS_TARGETS = listOf("apk", "aab", "native", ".so", "so 文件", "so层", "so 层", "ndk", "dex")

    fun needed(userText: String): Boolean {
        val text = userText.lowercase()
        if (text.isBlank()) return false
        if (BUILD_WORDS.any { text.contains(it) }) return true
        // apk 分析 / native 分析：目标词 + 分析动作同时出现才算（避免"apk 是什么"这类纯问答被误注入）。
        // 不能直接用 TaskComplexity.isBuildTask：它把"写一个页面"也算 build，会把普通开发任务误判成构建类。
        return ANALYSIS_TARGETS.any { text.contains(it) } && ANALYSIS_WORDS.any { text.contains(it) }
    }

    fun instruction(): String =
        "【客户端】该任务是构建/分析类，第一步先调用 cloud_env 查能力；有对应能力直接 cloud_run。"
}
