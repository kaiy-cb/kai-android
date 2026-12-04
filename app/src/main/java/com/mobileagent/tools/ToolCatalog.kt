package com.mobileagent.tools

import com.mobileagent.agent.CloudText

/**
 * 工具目录：核心常驻 + 扩展按需启用。
 *
 * ## 为什么要有这个文件（2026-10-27 整改 P1-1）
 *
 * 真机实测（`probe_prompt`）：68 个工具的「名字 + 描述 + 参数 schema」每轮要发
 * **2.7 万字符（≈20k token 的请求体）**，而模型实际用到的通常只有 5~8 个。
 * 更糟的是"选择困难"：工具越多，弱模型越容易选错、选慢、绕路。
 *
 * 业界已验证的做法是**分层**：常驻十几个原子工具，专业能力按需加载。
 * 这里用最简单可靠的形式实现——模型调 `use_tools` 说"我要 reverse 组"，
 * 本轮后续步骤就把该组工具暴露出来。
 *
 * ## 设计约束（都是踩过的坑）
 *
 * 1. **绝不静默丢失能力**：无法归类的工具默认可见（fail-open），新增工具不会被误藏。
 * 2. **能力目录常驻提示词**：模型必须知道"有这组能力可以要"，否则又会回答"我没有这个工具"。
 * 3. **启用状态按轮次**：新任务回到核心集合，避免上一轮的启用状态污染。
 * 4. **隐藏 ≠ 禁用**：即使没启用，模型显式调用同名工具仍会执行（ToolRegistry 按名查找）。
 */
object ToolCatalog {

    /** 每轮都暴露的核心工具：够完成 90% 的日常任务。 */
    val CORE: Set<String> = setOf(
        // 文件与命令
        "run_shell", "read_file", "write_file", "edit_file", "list_dir", "search_files",
        // 代码库智能（2026-10-27 用户要求：先懂项目再改）：repo_map + 结构化搜索 + 多文件补丁
        "repo_map", "search_code", "apply_patch",
        // 联网
        "web_search", "web_fetch", "download_file",
        // 界面
        "dump_screen", "screenshot", "tap", "swipe", "input_text", "open_app", "press_key",
        // 元能力
        "todo_write", "ask_user", "use_skill", "use_tools",
        // 交付物声明（DSH tool-present 移植）：让模型显式说"这轮交付了哪些文件"
        "present",
        // 计划图（2026-10-27 用户要求：规划 agent 拆任务 + 验收器）
        "plan",
        // MCP 网关：装了 MCP 的用户不该因为"组没启用"而失去它（这两个本身很小）
        "mcp_call", "mcp_list_tools",
    )

    /**
     * 常驻暴露、**不需要 use_tools 启用**的"验证/网页"工具（2026-10-28 四档调优）。
     *
     * 真机 A/B（写单文件 HTML + 渲染验证）显示：preview_html / browser_* 在四档都要用，
     * 但它们在扩展组里 → 模型先花一整轮 `use_tools` 才拿到，白付 15~30s。
     * 这里把「高频 + 描述短」的 4 个直接常驻（每步多几百字符，换掉一整轮 LLM 往返，划算）：
     * - preview_html：本地 HTML 离屏渲染（快速/标准/专家/自动都要用它验证）；
     * - browser_open / browser_snapshot / browser_screenshot：网页/UI 验证三件套；
     * - browser_click / browser_input / browser_scroll / browser_close 仍按 browser 组按需启用。
     */
    val ALWAYS_EXPOSED: Set<String> = setOf(
        "preview_html",
        "browser_open",
        "browser_snapshot",
        "browser_screenshot",
        // 2026-10-30 用户要求"验证默认走后台虚拟屏、不要离开聊天界面"：
        // open/screenshot 两件套常驻（否则模型要先 use_tools 才拿到，白绕一轮）。
        // tap/swipe/close 仍在 backdisplay 组里按需启用。
        // 2026-11-01 审计 P2-1 补充：这两个名字还受「后台虚拟屏验收」实验开关控制——
        // 开关关闭（默认）时 ToolRegistry.defs() 经 ToolExposure.BACKGROUND_VERIFY_TOOLS 把它们
        // 从每轮 schema 里滤掉（工具层本来就会硬拒，这里只为省 token / 不引导模型白调）。
        "backdisplay_open",
        "backdisplay_screenshot",
    )

    /** 扩展组 → 工具名。组名要短、可拼写、语义清楚（模型要能猜对）。 */
    val GROUPS: Map<String, Set<String>> = mapOf(
        "reverse" to setOf(
            "apk_info", "apk_analyze", "apk_diff", "apk_unpack_check", "apk_repack_lab",
            "dex_fix", "dex_dump", "il2cpp_probe", "case_start", "case_note", "case_finish", "playbook",
            "capture_workbench", "frida_env", "frida_deploy", "frida_template", "frida_run",
            "frida_commands", "frida_detection_audit", "linux_toolchain", "probe_env",
        ),
        /** 内存（2026-11-16 P0①）：maps 解析、按类型读写、数值扫描/变值筛选、指针链——改数值/血量/坐标的地基。 */
        "mem" to setOf("mem_ops"),
        "build" to setOf("android_build", "apply_draft", "cloud_run", "cloud_env", "cloud_ide"),
        "browser" to setOf(
            "browser_open", "browser_click", "browser_input", "browser_scroll",
            "browser_snapshot", "browser_screenshot", "browser_close",
            // 2026-10-29：网页验收两件套（结构化体检 + 声明式断言）。
            // 不放进 ALWAYS_EXPOSED：描述较长，且只在网页任务里用；
            // 但启用 browser 组就一起拿到，模型不用再猜。
            "browser_probe", "browser_assert",
        ),
        /** 验收契约（2026-10-29）：按任务类型跑机器可判的验收，失败不许交付。 */
        "verify" to setOf("accept_check"),
        /** 后台虚拟屏（2026-10-30）：不切前台地验证/操作其它 App（需要 root 或 Shizuku）。 */
        "backdisplay" to setOf(
            "backdisplay_open", "backdisplay_screenshot", "backdisplay_tap",
            "backdisplay_swipe", "backdisplay_close",
        ),
        "terminal" to setOf(
            "terminal_open", "terminal_input", "terminal_read", "terminal_run",
            "terminal_list", "terminal_close",
        ),
        "subagent" to setOf("spawn_agent", "spawn_agents"),
        /** 记忆类：只在用户打开「记忆」开关时自动启用（见 AgentLoop）。 */
        "memory" to setOf("remember_preference", "memory_write"),
        /** 代码工作流（2026-10-27 新增）：git 需要 Linux 环境里的 git；工作区存在时自动启用。 */
        "code" to setOf(
            "git_status", "git_diff", "git_commit", "git_log", "git_branch",
            "git_checkpoint", "git_push", "git_pr",
        ),
        "misc" to setOf(
            "http_request", "list_apps", "open_deep_link", "crash_report", "wait", "self_test",
            "preview_html", "ui_diff", "web_structure_diff",
        ),
        /**
         * 团队协作（DSH agent-team 移植，2026-11-07 P1.3）：共享任务板 + 成员信箱。
         *
         * 为什么不常驻：两个工具的 schema 不小，而大多数单代理任务用不上；专家档会自动
         * 打开全部组（见 AgentLoop.prepareToolScope），团队任务也可 `use_tools team` 启用。
         * 任务板是本地元数据（不碰用户文件/设备），子代理也可以用来认领/完成自己的任务。
         */
        "team" to setOf("team_task", "team_message"),
        /**
         * 定时任务（DSH schedule 移植，2026-11-07 P1.3 步3）：一次/每天/每周/每月到点把指令发进会话。
         *
         * 为什么不常驻：大多数任务用不上；而"每天 9 点提醒"这类需求出现时，模型应当能从能力目录里
         * 看见 `schedule` 组并 `use_tools schedule` 启用（专家档自动全开）。
         */
        "schedule" to setOf("schedule"),
    )

    /** 云端环境工具：云端开关关闭时不能出现在能力目录里（避免提示词里"假开放"）。 */
    private val CLOUD_TOOLS: Set<String> = setOf("cloud_run", "cloud_env", "cloud_ide")

    /**
     * 给模型看的组说明：正文随云端内容包下发（`catalog.group.<组名>`），本地只留极短兜底。
     *
     * 为什么兜底必须留：能力目录是每轮常驻提示词的一部分，断网/首登没拉到内容包时，
     * 模型仍要知道"有这么一组能力可以要"，否则会回答"我没有这个工具"。
     */
    private fun groupHint(group: String, cloudEnabled: Boolean): String {
        if (group == "build" && !cloudEnabled) return "构建/原生编译（本机）"
        return CloudText.text(
            "catalog.group.$group",
            when (group) {
                "reverse" -> "APK 分析/逆向/Frida/Linux 工具链"
            "mem" -> "进程内存：maps、按类型读写、数值扫描/变值筛选、指针链"
                "build" -> "构建/原生编译/云端工具（cloud_run/cloud_env/cloud_ide）"
                "browser" -> "内置浏览器"
                "verify" -> "交付验收"
                "backdisplay" -> "后台虚拟屏"
                "terminal" -> "持久终端"
                "subagent" -> "并行子代理"
                "memory" -> "长期记忆"
                "code" -> "git 工作流"
                "misc" -> "杂项工具"
                "team" -> "团队协作"
                "schedule" -> "定时任务"
                else -> "扩展能力"
            },
        )
    }

    /**
     * 这组工具**什么时候该用**（2026-11-10 用户要求：目录每行补"何时用"，模型才知道按任务选组）。
     * 文案同样允许云端覆盖（`catalog.when.<组名>`），本地兜底保持一句话、可行动。
     */
    fun whenToUse(group: String): String = CloudText.text(
        "catalog.when.$group",
        when (group) {
            "reverse" -> "改 APK/SO、脱壳加固、Frida/Hook、内存/协议分析、游戏逆向"
            "mem" -> "改游戏数值/血量/坐标、追踪指针链、验证内存里的关键变量"
            "build" -> "构建/打包/云端编译"
            "browser" -> "网页操作并截图验证"
            "verify" -> "交付前跑机器验收"
            "backdisplay" -> "不切前台验证其它 App"
            "terminal" -> "持久 shell/交互命令"
            "subagent" -> "并行调研/起草"
            "memory" -> "记住长期偏好/事实"
            "code" -> "git 状态/差异/提交"
            "misc" -> "HTTP/深链/预览 diff"
            "team" -> "任务板/互发消息"
            "schedule" -> "定时提醒/自动任务"
            else -> "需要这类扩展能力时"
        },
    )

    /**
     * 工具 → 商业化功能点。
     *
     * **这是"软锁"，不是安全边界。** 工具在客户端本地执行，改客户端就能绕过；
     * 它解决的是用户体验（别让人以为能用、点进去才报错）与运营灵活性
     * （服务端改 min_plan → 客户端下次拉快照即生效，不用发版）。
     *
     * 真正的硬锁是"执行所需物在服务端"：技能正文、提示词、编排决策、模型调用。
     * 见 docs/CLOUD-FIRST-ARCHITECTURE-2026-10-27.md 第 3 节。
     */
    /**
     * 工具 → 商业功能点映射（用于"软锁"）。
     *
     * 2026-11-07 用户拍板：**除云同步外全部免费** —— 逆向工作台、手机端构建、并行子代理都是主航道能力，
     * 不再挂任何付费功能点。保留这个空映射与 [featureLabel]，方便未来出现"运营开关/灰度"时接线，
     * 但**不要**再把它当收费门禁用（收费只剩云同步，且云同步不走工具层）。
     */
    val FEATURE_OF_TOOL: Map<String, String> = emptyMap()

    /** 功能点的中文名（用于提示文案；未知则回退 key）。 */
    val FEATURE_LABELS: Map<String, String> = mapOf(
        "agent_run" to "任务执行",
        "multi_agent" to "并行子代理",
        "reverse_workbench" to "逆向与安全工作台",
        "android_build" to "手机端 Android 构建",
        "cloud_model" to "云端模型",
        "long_task" to "异步长任务",
        "cloud_skill" to "云端技能库",
        "report_export" to "报告导出",
    )

    /** 这个工具受哪个功能点管（不受管返回 null）。 */
    fun featureOf(toolName: String): String? = FEATURE_OF_TOOL[toolName]

    fun featureLabel(feature: String?): String? =
        if (feature == null) null else FEATURE_LABELS[feature] ?: feature

    /** 反向索引：工具名 → 组名。 */
    private val groupOf: Map<String, String> = buildMap {
        GROUPS.forEach { (group, names) -> names.forEach { put(it, group) } }
    }

    /**
     * 这个工具本轮是否暴露给模型。
     *
     * 归类规则：核心集合 → 是；在某个已知组 → 看该组是否启用；
     * 都不在（新增工具忘了归类）→ **默认暴露**，宁可多占一点 schema 也不能让能力消失。
     */
    fun isExposed(name: String, enabledGroups: Set<String>): Boolean {
        if (name in CORE) return true
        // 2026-10-28 四档调优：验证/网页高频工具常驻，不再要求模型先 use_tools（省一整轮往返）
        if (name in ALWAYS_EXPOSED) return true
        val group = groupOf[name] ?: return true
        return group in enabledGroups
    }

    /** 把用户/模型给的 token 解析成组名（支持组名、中文别名、工具名）。 */
    fun resolveGroup(raw: String?): String? {
        val t = raw?.trim()?.lowercase().orEmpty()
        if (t.isEmpty()) return null
        if (GROUPS.containsKey(t)) return t
        groupOf[t]?.let { return it }
        // 常见中文说法
        return when {
            t.contains("逆向") || t.contains("破解") || t.contains("frida") || t.contains("apk") -> "reverse"
            t.contains("构建") || t.contains("编译") || t.contains("打包") -> "build"
            t.contains("浏览器") || t.contains("网页操作") -> "browser"
            t.contains("终端") || t.contains("terminal") -> "terminal"
            t.contains("子代理") || t.contains("并行") || t.contains("subagent") -> "subagent"
            t.contains("团队") || t.contains("任务板") || t.contains("协作") || t.contains("信箱") -> "team"
            t.contains("定时") || t.contains("提醒") || t.contains("schedule") -> "schedule"
            else -> null
        }
    }

    /**
     * 生成「能力目录」文本，注入系统提示词。
     * 只列组名 + 一句话 + 代表性工具名，不列全部 —— 目的是让模型知道"可以要"。
     *
     * @param includeSubagent 只有实际档位是专家（或自动升级到专家）才允许为 true；
     *   快速/标准档必须隐藏 subagent 组，否则模型会声称"我能开子代理"（2026-10-28 真机反馈）。
     * @param cloudEnabled 云端环境关闭时隐藏 cloud_run/cloud_env（默认 true 保持旧行为）。
     */
    fun catalogText(includeSubagent: Boolean = true, cloudEnabled: Boolean = true): String = buildString {
        // 2026-10-28：目录的"怎么做"与组说明搬云端内容包（catalog.*），本地只留短兜底。
        appendLine(
            CloudText.text(
                "catalog.intro",
                "### 扩展能力（需要时用 use_tools 启用）",
            ),
        )
        GROUPS.forEach { (group, names) ->
            if (group == "subagent" && !includeSubagent) return@forEach
            var visibleNames = if (includeSubagent) {
                names
            } else {
                names.filterNot { it == "apply_draft" || it == "spawn_agent" || it == "spawn_agents" }
            }
            if (!cloudEnabled) visibleNames = visibleNames.filterNot { it in CLOUD_TOOLS }
            val sample = visibleNames.take(4).joinToString("、")
            appendLine("- `$group`：${groupHint(group, cloudEnabled)}；何时用：${whenToUse(group)}（$sample）")
        }
        append(
            CloudText.text(
                "catalog.usage",
                "用法：调用 use_tools 启用组，之后直接调用组内工具。",
            ),
        )
        // 状态按轮次：AgentLoop 每轮开始会 begin() 重置，隔轮不会保留（见 ToolScopeState）。
        append("\n注意：工具组只在同一轮有效，新一轮需要重新 use_tools 启用。")
    }
}


