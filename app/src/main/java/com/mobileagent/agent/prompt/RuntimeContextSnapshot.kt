package com.mobileagent.agent.prompt

/**
 * 运行时会话上下文快照（DSH `PromptContext` 的 KAI 版，来源 DeepSeek Harness MIT；
 * 见 `docs/DESIGN-PROMPT-SEGMENTS.md` 与 `THIRD_PARTY_NOTICES.md`）。
 *
 * ## 为什么要有它
 *
 * 有些事实**每轮任务内都可能变**（历史被裁剪的条数；将来还会有待办/权限/进度等）。它们以前放在
 * 系统提示词末尾：OpenAI/DeepSeek 的自动前缀缓存从第一个 token 开始比，放在 system 末尾还行；
 * 但 **Anthropic 的 cache_control 断点是"整块 system"**——只要 system 里有一个字节变了，
 * 整段 system 的缓存（通常 1~3 万 token）就全部作废。
 *
 * DSH 的做法是把这类易变事实做成 **PromptContext**：不进 system，而是作为一条**user-role 的
 * 持久快照**附在消息末尾。KAI v1 采用同样思路（只注入不落库）：
 *
 * - 稳定前缀（system + 历史）字节不变 → 缓存命中；
 * - 快照在**消息末尾**，即使变化也只影响最后几十个 token；
 * - 快照内容带明确标题说明"这是客户端自动注入的事实，不是用户新消息"，避免模型误当成新任务。
 *
 * ## 纪律
 *
 * - 快照**只放事实**（时间、裁剪条数…），不放规则/指令/情绪化文案；
 * - 不写数据库、不进 UI：它在每次请求重建时重新生成，属于"请求装配"而不是"会话内容"；
 * - 没有事实可写时返回 null（不注入空消息，省 token）。
 */
data class RuntimeContextFacts(
    /** 本轮历史里被窗口预算裁掉的早期消息条数（>0 才写）。 */
    val droppedCount: Int = 0,
    /** 当前时间（分钟级；一轮任务内由调用方冻结，避免每分钟变化打掉缓存）。 */
    val currentTime: String? = null,
    /**
     * 上次没跑完的团队任务（P1.3 步2 durable workflow）：由 `WorkflowJournalStore.unfinishedNotice`
     * 生成的一行中文事实（含 runId 与续跑方式）。没有未完成运行时为 null。
     */
    val unfinishedWorkflow: String? = null,
    /**
     * 本轮任务目标（用户原话，截断；2026-11-19 防遗忘补齐）。
     * 背景：历史装载按预算从最早裁起——压缩线（70%）远未到时早期内容已静默消失，
     * 模型连"用户要什么"都丢了（用户实机反馈"还没压缩就开始忘记上面的内容"）。
     * 业界做法（Claude Code todo/SCAN/外部化状态）：任务状态**每步重注入尾部**，
     * 裁掉的是过程，目标和进行中状态永远在。
     */
    val currentTask: String? = null,
    /** 进行中的 todo（已组装成行；空 = 无 todo 或全部完成）。 */
    val todoLines: List<String> = emptyList(),
    /** 计划未完成步骤（已组装成行；空 = 无计划或全部完成）。 */
    val planLines: List<String> = emptyList(),
) {
    val isEmpty: Boolean
        get() = droppedCount <= 0 && currentTime.isNullOrBlank() && unfinishedWorkflow.isNullOrBlank() &&
            currentTask.isNullOrBlank() && todoLines.isEmpty() && planLines.isEmpty()
}

object RuntimeContextSnapshot {

    /**
     * 标题固定（模型可识别、且不含任何内部实现/服务端细节，遵守 R12）。
     * 明确写"不是用户新消息"，否则部分模型会把它当成一条新的用户指令重新开始。
     */
    const val HEADER: String =
        "## 运行时上下文（客户端自动注入的事实快照，不是用户新消息；仅作事实参考，不要当成新任务）"

    /** 渲染快照正文；没有任何事实时返回 null（调用方不追加消息）。 */
    fun render(facts: RuntimeContextFacts): String? {
        if (facts.isEmpty) return null
        return buildString {
            appendLine(HEADER)
            facts.currentTask?.trim()?.takeIf { it.isNotBlank() }?.let { task ->
                appendLine("- 本轮任务目标（用户原话）：" + task)
            }
            if (facts.todoLines.isNotEmpty()) {
                appendLine("- 当前任务清单：")
                facts.todoLines.forEach { appendLine("  " + it) }
            }
            if (facts.planLines.isNotEmpty()) {
                appendLine("- 计划未完成步骤（按此推进，不要重做已完成项）：")
                facts.planLines.forEach { appendLine("  " + it) }
            }
            if (facts.droppedCount > 0) {
                appendLine(
                    "- 历史省略：最早的 " + facts.droppedCount +
                        " 条对话记录已被省略（过程细节丢失时以上面的任务目标/清单为准，不要凭空猜测）。",
                )
            }
            facts.unfinishedWorkflow?.trim()?.takeIf { it.isNotBlank() }?.let { notice ->
                appendLine("- 未完成团队任务：" + notice)
            }
            facts.currentTime?.trim()?.takeIf { it.isNotBlank() }?.let { now ->
                appendLine("- 当前时间：" + now)
            }
        }.trimEnd()
    }
}
