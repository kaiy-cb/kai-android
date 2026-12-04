package com.mobileagent.agent

import com.mobileagent.tools.verify.TaskKind

/**
 * 验收闸门的话术与任务类型判定（2026-10-29 C 批）。
 *
 * ## 为什么需要它
 * 用户的抱怨是"能跑就行就交付了，它不会自己看哪里没做好"。
 * A/B 两批把工具做出来了（`accept_check` / `browser_assert` / `browser_probe`），
 * 但**没有强制力，工具就只是摆在那里**。这里补的是强制与话术。
 *
 * ## 实现位置（重要）
 * 真正的"打回"动作**没有新增控制流**，而是复用 [EvidenceGate] 的状态机：
 * - `accept_check` **通过** → 记为"验证动作"（清掉证据缺口）；
 * - `accept_check` **失败** → 记为"又改了东西"（重新打开证据缺口）；
 * 于是原有的证据闸门会自然把任务打回，且受原有「最多打回 N 次」限制。
 *
 * 这么做的原因很实际：AgentLoop 的 flow lambda 已经贴着 JVM 64KB 方法上限
 * （本轮实测两次 "Method too large"）。把闸门做成"状态机的一部分 + 话术助手"，
 * 既拿到闭环，又不把主循环撑爆。
 */
object AcceptanceGate {

    /** 关键词判任务类型（不调用模型；宁可保守返回 null，也不误拦）。 */
    fun kindOf(userText: String): TaskKind? {
        val t = userText
        if (t.isBlank()) return null
        // 游戏优先：经常同时出现"网页/页面"（游戏跑在浏览器里也算游戏）
        if (listOf("游戏", "小游戏", "game", "打砖块", "贪吃蛇", "俄罗斯方块").any { t.contains(it, true) }) {
            return TaskKind.GAME
        }
        if (listOf("网页", "页面", "前端", "网站", "html", "css", "js", "javascript", "小程序", "h5").any { t.contains(it, true) }) {
            return TaskKind.WEB
        }
        if (listOf("app", "应用", "安卓", "android").any { t.contains(it, true) }) {
            return TaskKind.APP
        }
        return null
    }

    /** 任务类型的中文名（话术用）。 */
    fun labelOf(kind: TaskKind?): String = when (kind) {
        TaskKind.WEB -> "网页"
        TaskKind.APP -> "App"
        TaskKind.GAME -> "游戏"
        else -> "产物"
    }

    /**
     * 收尾时"证据/验收缺口"的用户可读说明。
     *
     * 2026-10-29：原来只有"改了文件但没有验证结果"，用户看完仍然不知道"该让它做什么"。
     * 现在按任务类型直接指路（网页 → browser_assert，App/游戏 → accept_check），
     * 并明确写出"没通过机器验收"这个事实，而不是含糊的"如有风险"。
     */
    fun gapProblem(uiEvidenceGap: Boolean, userText: String): String {
        val kind = kindOf(userText)
        if (kind != null) {
            val how = when (kind) {
                TaskKind.WEB -> "先 browser_open 打开页面，再 browser_assert 跑断言"
                TaskKind.APP, TaskKind.GAME -> "accept_check(kind=" +
                    (if (kind == TaskKind.GAME) "game" else "app") + ", package=包名)"

                else -> "accept_check"
            }
            return "本轮 " + labelOf(kind) + "改动**没有通过机器验收**。" +
                "可以让它「继续验收」：$how；不通过就继续修，别停在「能跑」。"
        }
        return if (uiEvidenceGap) {
            "改了界面但没有截图/结构对比。"
        } else {
            "改了文件但没有验证结果（没跑构建/测试/读回）。"
        }
    }

    /**
     * 追加到 [EvidenceGate] 的验证指令后面的一句（让模型知道"验收"具体用哪个工具）。
     *
     * 只是个常量短句：放在 EvidenceGate 里会撑大主循环的方法体，放这里当纯函数。
     */
    fun acceptanceHint(): String =
        "如果是网页/App/游戏：网页用 browser_assert（先 browser_open），App/游戏用 accept_check；" +
            "只有断言/检查通过才算验过，截图不算。" +
            "（在聊天里预览还是切到前台，由「设置 → 工具与终端环境 → 预览与验收位置」决定。）"
}
