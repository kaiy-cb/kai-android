package com.mobileagent.agent

import com.mobileagent.tools.shell.CommandRisk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 「计划模式 / 目标模式」的**代码级**行为规则（纯逻辑，可单测）。
 *
 * 背景（2026-11-02 用户真机实测）：两个模式原本只是系统提示词里一行"工作模式：X"，
 * 云端提示词和 agent_pack 里都没有任何行为说明，代码里也没有闸门——
 * 计划模式实测第一件事就 write_file、全程不产出计划、不问确认，等于没有这个模式。
 *
 * 这里的规则在 [com.mobileagent.tools.ToolRegistry.execute] 与 AgentLoop 收口闸门执行，
 * 提示词只负责"让模型知道"，强制力在代码（项目铁律 R11）。
 */
object ModePolicy {

    /**
     * 计划模式允许调用的**只读**工具白名单（fail-closed：不在集合里的一律拒绝）。
     *
     * 2026-11-04 审计 P1（F2-3）：原来是"写盘工具黑名单"，扩展组后来新增的
     * `apk_repack_lab` / `dex_fix` / `case_*` / `linux_toolchain` / `accept_check` /
     * `backdisplay_*` / `git_branch` / `http_request` 等写盘或改设备工具漏在名单外，
     * 计划模式实测仍能改文件——与"只读探查、未修改任何东西"的承诺矛盾。
     * 改成白名单后：**没分类的工具默认被拒**；新增工具必须在
     * [PLAN_READ_ONLY_TOOLS] 与 [SIDE_EFFECT_TOOLS] 里二选一（`ModePolicyTest` 强制分类）。
     *
     * `run_shell` 不在这里：它按命令内容静态判定，见 [planModeBlockedTool]。
     */
    val PLAN_READ_ONLY_TOOLS: Set<String> = setOf(
        // 读文件 / 代码
        "read_file", "list_dir", "search_files", "search_code", "repo_map",
        // 联网只读
        "web_search", "web_fetch",
        // 读屏 / 截图 / 像素对比（取证不修改用户文件）
        "dump_screen", "screenshot", "list_apps", "ui_diff",
        // 内置浏览器只读（打开/回读页面、滚动；点击与输入会提交表单 → 拒绝）
        "browser_open", "browser_snapshot", "browser_screenshot", "browser_scroll",
        "browser_close", "browser_probe", "browser_assert", "web_structure_diff",
        // 逆向/环境取证：只读取 APK、设备与工具状态，不落盘、不执行
        "apk_info", "apk_unpack_check", "il2cpp_probe",
        "frida_env", "frida_commands", "probe_env", "playbook",
        // 云端环境查询（只读：问服务端有哪些能力/限制，不产生构建任务、不上传文件）
        "cloud_env",
        // git 只读
        "git_status", "git_diff", "git_log",
        // 元工具（计划、提问、开关工具组、读 MCP 清单；都不改外部世界）
        // present（DSH 交付声明）只登记"交付了哪些已存在的文件"，不改盘、不执行 → 计划模式放行。
        "plan", "todo_write", "ask_user", "confirm_route", "present",
        "use_skill", "use_tools", "mcp_list_tools",
        // 纯等待
        "wait",
        // 团队协作（P1.3，DSH agent-team 移植）：只读写**应用内部元数据**（任务板 JSONL/信箱），
        // 不改用户文件、不碰设备、不联网；计划模式下允许用它记录/认领探查任务（计划本身仍用 plan 工具）。
        "team_task", "team_message",
    )

    /**
     * 计划模式下**明确会被拒绝**的工具：写文件 / 改设备 / 执行命令 / 外部副作用。
     *
     * 只用于行为文档与覆盖测试；真正的判定仍以白名单为准（fail-closed），
     * 所以这里漏写一个工具也不会放行，只会让 `ModePolicyTest` 的分类覆盖测试报错。
     */
    val SIDE_EFFECT_TOOLS: Set<String> = setOf(
        // 文件 / 补丁写入
        "write_file", "edit_file", "apply_patch", "apply_draft", "download_file",
        // git 写
        "git_commit", "git_branch", "git_checkpoint", "git_push", "git_pr",
        // 构建 / 验收 / 抓包（会写产物或执行命令；cloud_build 会联网上传项目并下载 APK）
        // cloud_ide：会上传文件到云端并在云端落盘分析结果，计划模式下同样有外部副作用
        "android_build", "accept_check", "capture_workbench", "cloud_run", "cloud_ide",
        // 逆向工作台里会落盘/执行的部分（只读工具见白名单）；dex_dump 会拉起 App 并落产物；
        // mem_ops 读写其他进程内存（28a2d62 引入时漏分类，2026-11-16 补）
        "apk_analyze", "apk_diff", "apk_repack_lab", "dex_fix", "dex_dump", "mem_ops",
        "case_start", "case_note", "case_finish",
        "frida_deploy", "frida_run", "frida_template", "frida_detection_audit",
        "linux_toolchain", "preview_html", "self_test",
        // 终端（会话级状态 + 可执行命令）
        "terminal_open", "terminal_input", "terminal_read", "terminal_run",
        "terminal_list", "terminal_close",
        // 设备界面操作（"不修改任何东西"包括不点用户手机）
        "open_app", "open_deep_link", "tap", "swipe", "input_text", "press_key",
        "backdisplay_open", "backdisplay_screenshot", "backdisplay_tap",
        "backdisplay_swipe", "backdisplay_close",
        // 网页交互可能提交表单
        "browser_click", "browser_input",
        // 记忆写
        "memory_write", "remember_preference",
        // 第三方 / 网络副作用
        "mcp_call", "http_request", "crash_report",
        // 子代理：其只读白名单里含 preview_html / apk_analyze / crash_report 等会落盘的取证工具，
        // 计划模式承诺"未修改任何东西"，所以本轮不派生（用户确认计划后再用）。
        "spawn_agent", "spawn_agents",
        // 定时任务（P1.3 步3）：创建的是"未来自动跑 Agent"的任务（会花 token、会在用户不知情时执行）。
        // 计划模式只做规划、不落实调度——用户确认计划后再建。
        "schedule",
    )

    /** 计划模式唯一允许的 shell：命令能被静态证明为只读（ls/cat/grep/dumpsys 之类）。 */
    private const val PLAN_SHELL_DENIED =
        "【计划模式】run_shell 被拒绝：本轮只允许只读探查（如 ls / cat / grep / dumpsys 等）。" +
            "需要执行会修改文件或系统的命令时，请先把分步计划交给用户确认，再切换模式执行。"

    private val planToolDenied = { name: String ->
        "【计划模式】「$name」被拒绝：计划模式下不允许修改文件、设备或环境。" +
            "请只做只读探查，并用 plan 工具输出分步计划（含每步验收标准），然后停下等用户确认。"
    }

    /**
     * 计划模式的工具门禁：返回 null = 允许；返回字符串 = 拒绝原因（直接回给模型）。
     *
     * 判定顺序：`run_shell` 按命令静态判定 → 白名单放行 → 其余一律拒绝（fail-closed）。
     * 动态工具（如 MCP 内联 `mcp__*`）天然不在白名单里，同样被拒。
     *
     * 注意：这里**不检查计划是否已生成**——计划模式全程禁止写操作；
     * 用户确认的方式是「点开始执行」/切到其他模式，之后本轮模式不再是 PLAN，门禁自然解除。
     */
    fun planModeBlockedTool(name: String, argumentsJson: String): String? {
        if (name == "run_shell") {
            val cmd = extractCommand(argumentsJson)
            if (cmd != null && CommandRisk.isReadOnlyCommand(cmd)) return null
            return PLAN_SHELL_DENIED
        }
        return if (name in PLAN_READ_ONLY_TOOLS) null else planToolDenied(name)
    }

    private fun extractCommand(argsJson: String): String? = runCatching {
        Json.parseToJsonElement(argsJson).jsonObject["command"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()

    /**
     * 计划条目未完成时允许阻止收口的次数：
     * - 目标模式要求"自主连续执行到目标完成"，给更多纠偏机会（4 次）；
     * - 其它模式维持原有 2 次，避免无限循环。
     */
    fun planBlockLimit(mode: ChatMode): Int = if (mode == ChatMode.GOAL) 4 else 2

    /** 收口前是否必须先有计划：计划/目标模式都不允许"没有计划就收口"。 */
    fun requiresPlanBeforeFinish(mode: ChatMode): Boolean =
        mode == ChatMode.PLAN || mode == ChatMode.GOAL

    /** 计划模式必须先有计划的提醒话术（模型可读、用户可理解；不下命令、尊重停止意图）。 */
    fun planModeNeedsPlanMessage(): String =
        "【计划模式】还没有计划。请先用 plan 工具创建 2-12 步计划（每步写验收标准）；" +
            "本轮只做只读探查，禁止修改任何文件/设备；计划完成后停下等用户确认。"

    /** 目标模式必须先有计划的提醒话术。 */
    fun goalModeNeedsPlanMessage(): String =
        "【目标模式】还没有计划。请先用 plan 工具建立带验收标准的分步计划，" +
            "然后自主连续执行到全部步骤完成（除不可逆操作外不要停下来问用户）。"

    /** 目标模式计划未完成时的提醒（只给事实与判断依据，不下命令）。 */
    fun goalModeOpenPlanMessage(count: Int, steps: String): String =
        "【目标模式】目标还有 $count 步未完成（$steps）。先判断用户当前意图：" +
            "如果用户已要求停止/暂停，就保持停止、如实说明进度，不要继续执行；" +
            "如果用户仍在推进，则继续完成剩余步骤并补 evidence，不要提前收口。"

    /** 计划模式收口时的用户可见提示（UI 会据此弹「开始执行」确认）。 */
    const val PLAN_READY_NOTICE: String =
        "计划已生成（只读探查，未修改任何东西）。确认后点「开始执行」或回复「开始执行」继续。"

    /**
     * 目标模式：输入框上方常驻条的「目标」文案（2026-11-02 用户要求）。
     * 还没有计划/目标时给一句可操作的引导，而不是空白或套话。
     */
    fun goalBarText(goal: String?): String =
        goal?.trim()?.takeIf { it.isNotBlank() } ?: "目标模式已开启：发一条任务即设定目标"

    /** 目标模式：计划进度文案（如 "2/5"）；没有计划返回 null（不显示进度）。 */
    fun goalProgressText(done: Int, total: Int): String? = if (total > 0) "$done/$total" else null
}
