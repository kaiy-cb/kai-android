package com.mobileagent.agent

/**
 * 任务清单条目（由 todo_write 工具产生，展示在输入框上方的清单面板）。
 */
data class TodoItem(
    val text: String,
    val status: String, // pending | in_progress | done
) {
    val isDone: Boolean get() = status == "done"
    val isInProgress: Boolean get() = status == "in_progress"
}

/**
 * 把模型给的任意状态写法归一成三种内部状态（pending / in_progress / done）。
 *
 * 真机踩坑（0.1.11 修复）：模型有时把完成写成 `completed`（schema 里是 `done`），
 * 旧代码只认精确字符串 `done` → 已完成的第一步被当成"待办"，清单显示 0/6、
 * 后面的步骤却在转圈——用户看起来就是"第一条没走就跳第二条"。
 * 状态是模型自由生成的枚举值，不能假设它一定用 schema 里的那个词。
 */
fun normalizeTodoStatus(raw: String?): String {
    val s = raw?.trim()?.lowercase().orEmpty()
    return when (s) {
        "done", "completed", "complete", "finished", "success", "succeeded",
        "已完成", "完成" -> "done"
        "in_progress", "in-progress", "inprogress", "doing", "running", "active",
        "进行中", "进行" -> "in_progress"
        else -> "pending"
    }
}

/**
 * 把持久化计划图（plan 工具）映射成界面任务清单。
 *
 * 2026-11-02 用户反馈：模型改用 `plan` 工具后，输入框上方的任务清单卡片不出现了——
 * 因为卡片此前只认 `todo_write`。plan 的步骤本来就带状态（pending/in_progress/done/failed），
 * 信息比 todo 更全，直接映射即可（failed 保留在清单里并标注，避免看起来像没做完）。
 *
 * 纯函数便于单测：plan 为 null 或没有步骤时返回空列表（界面不显示空卡片）。
 */
fun planToTodoItems(plan: TaskPlan?): List<TodoItem> {
    val steps = plan?.steps.orEmpty()
    if (steps.isEmpty()) return emptyList()
    return steps.map { step ->
        val failed = step.status == PlanStore.STATUS_FAILED
        TodoItem(
            text = if (failed) "［失败］" + step.title else step.title,
            status = when (step.status) {
                PlanStore.STATUS_DONE -> "done"
                PlanStore.STATUS_IN_PROGRESS -> "in_progress"
                else -> "pending"
            },
        )
    }
}
