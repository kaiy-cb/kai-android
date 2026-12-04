package com.mobileagent.agent

/**
 * 会话工作模式（对齐 Codex 的 plan mode 思路，通过系统提示词约束行为）。
 */
enum class ChatMode(val id: String, val label: String, val hint: String) {
    /** 默认：正常理解任务 → 执行 */
    DEFAULT("default", "默认模式", "正常执行任务"),

    /** 计划模式：先只读探索给出计划，等用户确认后再动手 */
    PLAN(
        "plan",
        "计划模式",
        "先探索并给出分步计划，经你确认后才执行（不修改任何东西）",
    ),

    /** 目标模式：给定目标后自主多步推进，减少中途停下来问的频率 */
    GOAL(
        "goal",
        "目标模式",
        "围绕目标自主连续执行直到完成，必要时才回来确认",
    ),
    ;

    companion object {
        fun fromId(id: String?): ChatMode = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}
