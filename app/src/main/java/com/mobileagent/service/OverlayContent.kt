package com.mobileagent.service

import com.mobileagent.agent.TodoItem

/**
 * 执行浮层（"灵动岛"）的文案拼装——纯逻辑，可单测。
 *
 * 用户需求（真机反馈）：Agent 离开 KAI 去操作别的 App 时（打开软件、滑动界面），
 * 用户看不到它在干什么、下一步做什么。浮层要**把话说明白**：
 * - 第一行 = 当前正在做什么（带运行时长的状态文案，工具名+参数已在 [status] 里）；
 * - 第二行 = 计划视角的"正在做 / 下一步"（来自任务清单），没有清单就不显示；
 * - 第三行 = 最近一段流式输出/思考（让用户像在前台一样能瞄到它最后说了什么）；
 * - 需要审批/提问时，浮层切到"需要你确认"并点击回 KAI。
 */
object OverlayContent {

    data class Content(
        val title: String,
        val plan: String?,
        val recent: String? = null,
        /** 任务清单进度（0/0 表示没有清单）；UI 用它画进度条。 */
        val done: Int = 0,
        val total: Int = 0,
        /** 该任务已运行秒数；折叠小胶囊单独显示「302s」用。 */
        val elapsedSec: Long = 0,
    )

    /**
     * 折叠小胶囊只放得下一行短标题：去掉「 · 302s」这类尾巴再截断。
     * 秒数由胶囊第二行单独展示，避免标题被秒数挤占。
     *
     * 工具状态里常带参数（`正在执行 run_shell: date +%T; sleep 240`），
     * 胶囊放不下也没必要显示参数——只保留「正在执行 run_shell」。
     */
    fun compactTitle(title: String, maxChars: Int = 18): String {
        val t = title.trim()
        val head = t.substringBefore(" · ").ifBlank { t }
        val stripped = if (head.startsWith("正在")) {
            head.substringBefore("：").substringBefore(": ").trim()
        } else {
            head
        }
        val base = stripped.ifBlank { head }
        return if (base.length <= maxChars) base else base.take(maxChars - 1) + "…"
    }

    /** 进度比例（0f..1f）；没有清单时返回 0f，UI 只画轨道。 */
    fun progressFraction(done: Int, total: Int): Float {
        if (total <= 0) return 0f
        return (done.coerceIn(0, total)).toFloat() / total.toFloat()
    }

    /**
     * @param status 运行状态（形如「正在执行 tap：微信…」）
     * @param todos 任务清单（可能为空）
     * @param elapsedSec 该任务的已运行秒数
     * @param runningCount 同时在跑的任务数（>1 时在标题里注明）
     * @param recent 最近一段流式输出/思考（可为空）
     */
    fun build(
        status: String,
        todos: List<TodoItem>,
        elapsedSec: Long,
        runningCount: Int,
        recent: String? = null,
    ): Content {
        val base = status.trim().ifBlank { "正在执行…" }
        val suffix = if (runningCount > 1) " · 共 $runningCount 个任务" else ""
        val title = "$base · ${elapsedSec}s$suffix"

        val done = todos.count { it.isDone }
        val total = todos.size
        val counts = if (total > 0) "（$done/$total）" else ""
        val plan = when {
            total == 0 -> null
            else -> {
                val current = todos.firstOrNull { it.isInProgress }?.text
                val next = todos.firstOrNull { !it.isDone && !it.isInProgress }?.text
                when {
                    !current.isNullOrBlank() -> "正在做：$current$counts"
                    !next.isNullOrBlank() -> "下一步：$next$counts"
                    else -> null // 全部完成
                }
            }
        }
        return Content(
            title = title,
            plan = plan,
            recent = recent?.trim()?.replace("\n", " ")?.take(140)?.takeIf { it.isNotBlank() },
            done = done,
            total = total,
            elapsedSec = elapsedSec,
        )
    }

    /** 有审批/提问在等用户时，浮层切成提醒态。 */
    fun pending(title: String, hint: String): Content =
        Content("需要你确认：" + title.trim().replace("\n", " ").take(70), hint, null)
}
