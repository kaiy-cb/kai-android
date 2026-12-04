package com.mobileagent.agent

import com.mobileagent.frida.FridaCommands

/**
 * 逆向一条龙阶段闸门（批次 C v1，2026-11-16）。
 *
 * 把「triage → 选路 → 分析 → 动态验证 → 报告」从提示词里的建议，变成代码级可推进的阶段提示：
 * 模型已经走到哪一步、下一步该做什么，由代码算出来，每步最多注入一句，
 * 避免弱模型在取证阶段反复打转、或静态分析完就直接收口不验证。
 *
 * 纯函数对象：不持有状态、不依赖 Android 类型，便于单测；
 * 只在 REVERSE 档位、非有界小任务时生效，不做强制拦截（不误伤纯静态分析任务）。
 */
object ReverseFlowGate {

    /** 逆向任务的四个阶段（选路属于 TRIAGE 的产出，不单独设阶段）。 */
    enum class Stage(val label: String) {
        TRIAGE("取证与选路"),
        ANALYZE("静态分析"),
        HOOK("动态验证"),
        REPORT("落盘报告"),
    }

    /**
     * 本轮逆向流程状态。
     *
     * @param stages 已经走过的阶段（无序集合，阶段之间允许跳步）
     * @param nudges 已经注入过几句阶段提示（每轮有限额，避免每步都唠叨）
     */
    data class State(
        val stages: Set<Stage> = emptySet(),
        val nudges: Int = 0,
    )

    /** 每轮最多注入几句阶段提示（超出后不再提醒，交给收尾/证据闸门）。 */
    const val MAX_NUDGES = 4

    private val TRIAGE_TOOLS = setOf(
        "apk_info", "apk_analyze", "apk_unpack_check", "probe_env", "frida_env",
        "linux_toolchain", "frida_detection_audit", "device_info", "use_skill",
    )

    private val ANALYZE_TOOLS = setOf(
        "read_file", "search_code", "repo_map", "run_shell", "apk_diff", "dex_fix",
        "apk_repack_lab", "cloud_run", "cloud_ide", "skill",
    )

    private val HOOK_TOOLS = setOf(
        "frida_deploy", "frida_run", "frida_template", "frida_commands", "capture_workbench",
    )

    private val REPORT_TOOLS = setOf(
        "write_file", "edit_file", "apply_patch", "apply_draft", "present",
        "accept_check", "case_finish",
    )

    /** 工具 → 阶段；无关工具返回 null（不影响流程状态）。 */
    fun stageOf(tool: String): Stage? = when (tool) {
        in TRIAGE_TOOLS -> Stage.TRIAGE
        in ANALYZE_TOOLS -> Stage.ANALYZE
        in HOOK_TOOLS -> Stage.HOOK
        in REPORT_TOOLS -> Stage.REPORT
        else -> null
    }

    /** 记录一次工具调用（纯函数：返回新状态，便于测试与并发安全）。 */
    fun record(state: State, tool: String): State {
        val stage = stageOf(tool) ?: return state
        if (state.stages.contains(stage)) return state
        return state.copy(stages = state.stages + stage)
    }

    /** 批量记录（一轮里可能并行调多个工具）。 */
    fun recordAll(state: State, tools: Iterable<String>): State =
        tools.fold(state) { acc, tool -> record(acc, tool) }

    /** 还缺哪些阶段（按流程顺序）。 */
    fun missing(state: State): List<Stage> =
        Stage.values().filterNot { state.stages.contains(it) }

    /**
     * 算出「下一步该干什么」的一句提示。
     *
     * 规则刻意保守：
     * - 只在 REVERSE 档、非有界小任务时生效；
     * - 按流程顺序提示，但每个阶段有最低步数门槛（避免第一步就催 hook）；
     * - 每轮最多 [MAX_NUDGES] 句；
     * - 阶段齐全返回 null。
     *
     * @return 提示文本（null=不用提示）与新状态（nudges 已累加）
     */
    fun advance(
        state: State,
        step: Int,
        level: AgentLevel,
        smallScope: Boolean = false,
    ): Pair<String?, State> {
        if (level != AgentLevel.REVERSE || smallScope) return null to state
        if (state.nudges >= MAX_NUDGES) return null to state

        val hint = when {
            Stage.TRIAGE !in state.stages && step >= 2 -> TRIAGE_HINT
            Stage.ANALYZE !in state.stages && step >= 3 -> ANALYZE_HINT
            Stage.HOOK !in state.stages && step >= 5 -> HOOK_HINT
            Stage.REPORT !in state.stages && step >= 8 -> REPORT_HINT
            else -> null
        } ?: return null to state

        return hint to state.copy(nudges = state.nudges + 1)
    }

    /**
     * 收尾时的缺口说明；null=不缺（或还没形成可判断的流程）。
     *
     * 条件：已经走过至少 2 个阶段、步数 ≥ 8、仍缺关键阶段。
     * 只是提示，不改变「完成/未完成」判定。
     */
    fun closingNote(state: State, steps: Int): String? {
        if (steps < 8 || state.stages.size < 2) return null
        val gaps = missing(state)
        if (gaps.isEmpty()) return null
        return "【客户端·流程提示】本轮逆向流程还缺：" +
            gaps.joinToString("、") { it.label } +
            "。静态结论不等于验证结论：需要的话回一句「继续」按缺的阶段接着做。"
    }

    private const val TRIAGE_HINT =
        "【客户端·逆向阶段】先取证再动手：用 apk_info / apk_analyze 看清包信息、native 库与保护线索，" +
            "并给出选路结论（走静态、动态还是云端分析）；不要一上来就 hook。"

    private const val ANALYZE_HINT =
        "【客户端·逆向阶段】信息够了，进入静态分析：解包/反编译（jadx、rizin、云端分析）" +
            "定位关键函数、协议与加密点，把地址和调用关系写清楚，再决定 hook 哪里。"

    private val HOOK_HINT =
        "【客户端·逆向阶段】静态结论需要动态验证：frida_deploy 可一步部署 ${FridaCommands.serverBase()}，" +
            "再用 frida_run / capture_workbench 验证关键函数入参、返回值或协议字段；验证不了要说明原因。"

    private const val REPORT_HINT =
        "【客户端·逆向阶段】把结论落盘成报告（write_file）：证据路径、复现步骤、结论、未验证项。" +
            "只给聊天结论不算交付。"
}
