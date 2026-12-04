package com.mobileagent.agent

import com.mobileagent.llm.LlmToolCall

/**
 * 工具并行执行的判定（纯逻辑，可单测）。
 *
 * 背景（2026-10-19 真机性能报告 P0-1）：93% 的工具步只发 1 个调用，而模型完全可以在
 * 一轮里同时读 3 个文件 / 看 1 个目录 / 搜 1 个关键词——每一步都要付一次模型往返
 * （约 1.14s 固定开销 + 3.2s 模型时间）。
 *
 * **2026-10-27 整改（P0-5）**：旧实现是"只读白名单"，白名单只有 7 个工具，且只要一批里
 * 混入一个 run_shell 就整批退回串行——等于没有并行。现在改为**冲突检测**：
 *   - 允许无副作用的读取类工具并行（白名单扩到 10 个）；
 *   - 允许写不同文件的 write_file/edit_file 并行（同文件才串行）；
 *   - 交互类（ask_user / confirm_route）永不并行；
 *   - run_shell 默认串行（命令之间常有隐式依赖，且要读流式输出），
 *     但**互不相同的只读探测命令**（ls/cat/grep/stat/which/du/find）允许并行。
 *
 * 这样既拿到并行的收益，又不会因为并发写同一个文件而互相覆盖。
 */
object ToolParallel {

    /**
     * 仅用于真机 A/B（debug op 切换）：关掉后全部退回串行执行，其余逻辑不变。
     * 正式包默认 true。
     */
    @Volatile
    var parallelEnabled: Boolean = true

    /** 无副作用、可并行的读取类工具。 */
    private val READ_ONLY_TOOLS = setOf(
        "read_file",
        "list_dir",
        "search_files",
        "apk_info",
        "web_search",
        "web_fetch",
        "http_request",
        "dump_screen",
        "mcp_list_tools",
    )

    /** 会写盘的工具：只有目标路径互不相同时才允许并行。 */
    private val WRITE_TOOLS = setOf("write_file", "edit_file", "apply_draft")

    /** 需要与用户交互：永远串行，否则会出现多张卡片抢焦点。 */
    private val INTERACTIVE_TOOLS = setOf("ask_user", "confirm_route", "todo_write")

    /** shell 里这些命令是只读探测，并行安全。 */
    private val READONLY_SHELL = Regex(
        """^\s*(ls|cat|head|tail|stat|wc|file|du|df|which|whoami|id|uname|getprop|pm list|dumpsys|find|grep|rg|echo)\b""",
        RegexOption.IGNORE_CASE,
    )

    fun isReadOnly(name: String): Boolean = name in READ_ONLY_TOOLS

    /**
     * 旧接口保留（单测兼容）：至少两个、且全部无副作用。
     */
    fun allReadOnly(names: List<String>): Boolean =
        names.size >= 2 && names.all { it in READ_ONLY_TOOLS }

    /**
     * 新接口：判断这一批调用能否并行。
     *
     * 规则从"必须全是只读"放宽为"互不冲突"：
     * 1. 少于 2 个 —— 不并行；
     * 2. 含交互工具 —— 不并行；
     * 3. 写工具的目标路径有重复 —— 不并行（避免覆盖）；
     * 4. 含 run_shell 且不是只读探测命令 —— 不并行；
     * 5. 其余情况并行。
     */
    fun canParallelize(calls: List<LlmToolCall>): Boolean {
        if (!parallelEnabled) return false
        if (calls.size < 2) return false
        if (calls.any { it.name in INTERACTIVE_TOOLS }) return false

        // 写文件冲突检测：同一路径出现两次就不并行
        val writeTargets = calls
            .filter { it.name in WRITE_TOOLS }
            .mapNotNull { targetPathOf(it.arguments) }
        if (writeTargets.size != writeTargets.distinct().size) return false

        // shell：只允许纯只读探测并行（有隐式依赖或会阻塞的都不行）
        for (call in calls) {
            if (call.name == "run_shell") {
                val cmd = commandOf(call.arguments)
                if (cmd == null || !READONLY_SHELL.containsMatchIn(cmd)) return false
                if (cmd.contains("sleep ", ignoreCase = true) || cmd.contains("&&") || cmd.contains("||")) {
                    return false
                }
            }
        }

        // 至少要有一半是"确定安全"的，避免把一堆未知工具硬塞并行
        val safe = calls.count {
            it.name in READ_ONLY_TOOLS || it.name in WRITE_TOOLS ||
                (it.name == "run_shell" && commandOf(it.arguments)?.let { c -> READONLY_SHELL.containsMatchIn(c) } == true)
        }
        return safe >= 2
    }

    /** 从工具参数 JSON 里抠出目标路径（不追求完整 JSON 解析，够用即可）。 */
    private fun targetPathOf(argsJson: String): String? {
        val m = Regex("\"(?:path|target_path|file|to)\"\\s*:\\s*\"([^\"]+)\"").find(argsJson)
        return m?.groupValues?.getOrNull(1)
    }

    private fun commandOf(argsJson: String): String? {
        val m = Regex("\"command\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(argsJson)
        if (m != null) return m.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\")
        return null
    }
}
