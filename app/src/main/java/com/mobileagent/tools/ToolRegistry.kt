package com.mobileagent.tools

import com.mobileagent.llm.LlmToolDef
import com.mobileagent.mcp.McpRepository
import com.mobileagent.tools.shell.ShellTools
import com.mobileagent.tools.ui.UiSensitivePolicy
import com.mobileagent.tools.ui.UiTools
import com.mobileagent.tools.web.WebTools
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject

/**
 * 工具注册表：终端/文件工具 + 手机界面工具 + 任务清单 + MCP 插件工具。
 */
private val CLOUD_TOOL_NAMES = setOf("cloud_run", "cloud_env", "cloud_ide")

/** 云端编译开关：关闭时云端工具不暴露（纯逻辑，单测锁定）。 */
internal fun cloudToolAdmitted(name: String, cloudBuildEnabled: Boolean): Boolean =
    cloudBuildEnabled || name !in CLOUD_TOOL_NAMES

@Singleton
class ToolRegistry @Inject constructor(
    private val json: Json,
    private val uiTools: UiTools,
    private val browserTools: com.mobileagent.tools.browser.BrowserTools,
    private val terminalTools: com.mobileagent.tools.terminal.TerminalTools,
    shellTools: ShellTools,
    webTools: WebTools,
    askUserTool: AskUserTool,
    confirmRouteTool: ConfirmRouteTool,
    crashReportTool: CrashReportTool,
    skillTool: SkillTool,
    mcpListToolsTool: com.mobileagent.tools.mcp.McpListToolsTool,
    mcpCallTool: com.mobileagent.tools.mcp.McpCallTool,
    apkInfoTool: com.mobileagent.tools.apk.ApkInfoTool,
    // 专业工作台：案件/证据/报告 + APK 一键分析/版本对比
    private val caseTools: com.mobileagent.cases.CaseTools,
    private val apkWorkbench: com.mobileagent.tools.apk.ApkWorkbenchTools,
    // Frida 动态分析工作台：环境检查/模板/命令/受控执行
    private val fridaTools: com.mobileagent.frida.FridaTools,
    // 手机里的电脑工具链（内置 Linux 环境）
    private val toolchainTools: com.mobileagent.toolchain.ToolchainTools,
    // 检测点体检 + 脱壳/重打包工作台
    private val detectTools: com.mobileagent.frida.DetectTools,
    private val unpackTools: com.mobileagent.tools.apk.UnpackTools,
    // 真机自检（每次更新后验证核心链路）
    private val selfTestTool: com.mobileagent.selftest.SelfTestTool,
    // 领域作战手册（逆向/安全/破解/开发标准流程）
    private val playbookTool: PlaybookTool,
    // Frida 服务端自动部署
    private val fridaDeployTool: com.mobileagent.frida.FridaDeployTool,
    private val memOpsTool: com.mobileagent.tools.memory.MemOpsTool,
    // 脱壳/重打包、抓包、UI 截图对比
    private val repackLabTool: com.mobileagent.tools.apk.RepackLabTool,
    private val captureTools: com.mobileagent.tools.web.CaptureTools,
    private val uiDiffTool: com.mobileagent.tools.ui.UiDiffTool,
    // 本地 HTML 离屏渲染成 PNG（UI 验收证据，不联网；impl-exec 新增）
    private val previewHtmlTool: com.mobileagent.tools.ui.PreviewHtmlTool,
    // DEX 修复（脱壳产物可用性）
    private val dexFixTool: com.mobileagent.tools.apk.DexFixTool,
    // 内存 dump DEX 自动脱壳（frida-dexdump 一条龙，2026-11-16 逆向 P0③）
    private val dexDumpTool: com.mobileagent.tools.apk.DexDumpTool,
    // il2cpp 探针 + Web 结构 diff
    private val il2CppProbeTool: com.mobileagent.tools.apk.Il2CppProbeTool,
    // 手机端 Android 构建链（aapt2/d8/apksigner）
    private val androidBuildTool: com.mobileagent.tools.android.AndroidBuildTool,
    private val structureDiffTool: com.mobileagent.tools.web.StructureDiffTool,
    rememberPreferenceTool: com.mobileagent.experience.RememberPreferenceTool,
    memoryTool: com.mobileagent.tools.MemoryTool,
    private val approvalGate: ApprovalGate,
    /** 云端任务等待时通过提问卡片让用户选「继续等待 / 取消任务」。 */
    private val questionGate: QuestionGate,
    private val mcpRepository: McpRepository,
    private val settings: com.mobileagent.data.settings.SettingsRepository,
    /** 商业化权益（软锁）：受管工具执行前先看本地授权，避免"点了才报错"。 */
    private val entitlements: com.mobileagent.data.repo.EntitlementRepository,
    private val client: com.mobileagent.llm.LlmDispatcher,
    // P1-2：子代理执行前向服务端申请 run 许可（免费/未授权拿不到）。
    private val runGuard: com.mobileagent.data.repo.RunGuard,
    // 2026-10-27 计划图/规划器：PlanTool 没给 steps 时可调用 TaskPlanner 生成结构化计划。
    private val taskPlanner: com.mobileagent.agent.TaskPlanner,
    // 2026-10-27 代码库智能/补丁/git：工具组由注册表直接持有，避免再走 Hilt 多绑定。
    private val shellExecutor: com.mobileagent.execution.ShellExecutor,
    /** 团队共享任务板/信箱（DSH agent-team 移植，2026-11-07 P1.3；按会话持久化、跨子代理共享）。 */
    private val teamTaskBoard: com.mobileagent.agent.team.TeamTaskBoard,
    /** 定时任务排程/列表（DSH schedule 移植，2026-11-07 P1.3 步3）。 */
    private val scheduleManager: com.mobileagent.service.ScheduleManager,
    private val automationStore: com.mobileagent.automation.AutomationStore,
    /** 本地代码插件（Node 宿主，工具/提示词 MVP）。 */
    private val codePlugins: com.mobileagent.plugin.code.CodePluginManager,
    private val account: com.mobileagent.data.repo.KaiAccountRepository,
    private val okHttp: okhttp3.OkHttpClient,
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context,
) {

    internal companion object {
        /** 审计 P1：这些高危工具禁止"记住 *"（参数必须具体，否则一次点击=永久放开全部参数）。 */
        val NO_WILDCARD_REMEMBER = setOf(
            "frida_deploy", "frida_run", "frida_template", "frida_detection_audit",
            "apk_repack_lab", "dex_fix", "capture_workbench", "android_build",
            "web_structure_diff", "ui_diff", "download_file", "http_request", "browser_open",
            // 审计 SEC-03：mcp_call 是第三方工具的网关，与内联 mcp__* 同级；
            // 一次"记住"若写成 `allow mcp_call *`，等于永久放开所有第三方工具。
            "mcp_call",
            // 2026-10-27 代码工具：补丁可改任意文件、git 分支/提交影响仓库历史——
            // 不允许"记住 *"一次永久放开所有参数。
            "apply_patch", "git_commit", "git_branch",
            // restore 会覆盖工作区文件；push/PR 有外部副作用。
            "git_checkpoint", "git_push", "git_pr",
        )

        /** 记忆类工具：关掉开关时它们不出现在工具表里，硬调也会被拒。 */
        const val REMEMBER_TOOL = "remember_preference"
        const val MEMORY_WRITE_TOOL = "memory_write"
        val MEMORY_TOOLS = setOf(REMEMBER_TOOL, MEMORY_WRITE_TOOL)

        /**
         * 子代理的只读工具白名单（代码里定死，模型无从扩展）。
         *
         * 2026-10-29：从 6 个扩到"够做验收"的一组。
         * 起因：专家档的 verify 子代理只能读文件（连 run_shell / ui_diff / 浏览器都拿不到），
         * 所谓"自己验一遍"实际只是"再读一遍代码"，于是才会出现"能跑就行"就交付。
         *
         * 准入标准：**只读 / 只取证，不产生不可逆副作用**。
         * 故意不放的：tap、input_text、press_key、open_app（会动用户界面）；
         * run_shell、write_file、apply_patch、git_*（会改世界）；http_request（可 POST）。
         * 子代理要"跑测试/构建"这类写操作，仍应由主 Agent 做（有审批与检查点）。
         */
        val SUBAGENT_TOOL_WHITELIST = listOf(
            // 读文件 / 代码
            "list_dir", "read_file", "search_files", "repo_map", "search_code",
            // 读屏 / 截图 / 像素对比（验收证据）
            "dump_screen", "screenshot", "ui_diff", "list_apps",
            // 网页与内置浏览器（读 DOM/结构、看页面；不点不输入）
            "web_search", "web_fetch", "web_structure_diff",
            "browser_open", "browser_snapshot", "browser_screenshot", "browser_close",
            // 产物/环境取证
            "preview_html", "apk_info", "apk_analyze", "apk_unpack_check", "self_test",
            "crash_report", "probe_env",
            // 团队协作（P1.3）：任务板/信箱只写本地元数据（不改用户文件/设备，可回放）；
            // 子代理必须能认领/完成自己那份任务、给队友发明确消息，否则"共享任务板"名存实亡。
            "team_task", "team_message",
        )

        /** 会直接操作前台 App 的界面工具：SEC-08 的敏感包/密码框判定只对这些有意义。
         *  R2-P1 误伤收敛：swipe（滚动）不再算——滚动无副作用，每次都问会把用户逼去 YOLO。 */
        val UI_SENSITIVE_TOOL_NAMES = setOf("tap", "input_text")

        /** 子代理/草稿落盘：仅专家档（含自动升级到专家）可用，工具层硬门禁。 */
        val SUBAGENT_ONLY_TOOLS: Set<String> = setOf("spawn_agent", "spawn_agents", "apply_draft")

        /** 纯逻辑（可单测）：该工具是否允许"记住 *"（高危工具不允许）。 */
        fun allowsWildcardRemember(name: String): Boolean = name !in NO_WILDCARD_REMEMBER
    }

    // 2026-10-27 代码库智能（repo_map/search_code）：先懂项目再动手。
    // 声明提前到 subagentTools 之前 —— 子代理白名单要用它们做验收取证。
    private val repoMapTool = com.mobileagent.tools.codeintel.RepoMapTool(appContext)
    private val searchCodeTool = com.mobileagent.tools.codeintel.SearchCodeTool(appContext)

    private val shellMap: Map<String, AgentTool> = shellTools.all().associateBy { it.name }
    private val uiMap: Map<String, AgentTool> = uiTools.all().associateBy { it.name }
    private val webMap: Map<String, AgentTool> = webTools.all().associateBy { it.name }
    private val todo: AgentTool = TodoTool()
    /** 交付物声明（移植自 DSH `tool-present`，MIT；见 docs/DESIGN-WORKSPACE-CHANGES.md）。 */
    private val presentTool: AgentTool = PresentTool()

    /**
     * 团队协作（DSH agent-team 移植，2026-11-07 P1.3）：共享任务 DAG + 成员信箱。
     * 按会话持久化（JSONL 只追加、可回放），子代理与主对话共享同一块任务板。
     */
    private val teamTaskTool: AgentTool = TeamTaskTool(teamTaskBoard)
    private val teamMessageTool: AgentTool = TeamMessageTool(teamTaskBoard)

    /**
     * 定时任务（DSH schedule 移植，2026-11-07 P1.3 步3）：一次/重复（rrule 子集）到点把指令发进会话。
     * 风险 MEDIUM（会创建未来自动运行的任务），首次使用走审批。
     */
    private val scheduleTool: AgentTool = ScheduleTool(scheduleManager, automationStore)

    /** 云端任务实现（内部共用上传/排队/下载；不再直接对模型暴露 cloud_build）。 */
    private val cloudBuildTool: com.mobileagent.tools.cloud.CloudBuildTool =
        com.mobileagent.tools.cloud.CloudBuildTool(appContext, account, questionGate, okHttp)

    /** 通用云端任务入口：能力由 cloud_env 能力清单驱动。 */
    private val cloudRunTool: AgentTool =
        com.mobileagent.tools.cloud.CloudRunTool(cloudBuildTool)

    /** 云端环境查询：告诉模型云端有哪些能力、限制与当前账号可用性（只读，不产生费用）。 */
    private val cloudEnvTool: AgentTool =
        com.mobileagent.tools.cloud.CloudEnvTool(appContext, account, okHttp)

    /**
     * 云端逆向工作台（会话式）：一次分析、反复查询。
     * 与 cloud_run 的分工：cloud_run 是"跑一次出报告"，本工具是"边看边问"。
     */
    private val cloudIdeTool: AgentTool =
        com.mobileagent.tools.cloud.CloudIdeTool(appContext, account, questionGate, okHttp)

    /**
     * 子代理可用的只读工具子集（按白名单从**所有工具组**里取）。
     *
     * 2026-10-29 修复两个问题：
     * 1) 池子原来只拼了 `shellMap + uiMap + webMap` → 白名单里写 `ui_diff`/`browser_open`/
     *    `apk_info` 这类工具时**找不到实例**，静默失效（和 RouteGate.postNotice 同类事故）。
     *    现在把浏览器/APK 工作台/脱壳/取证等组和单例工具一并纳入候选池。
     * 2) 白名单只有 6 个读文件工具 → verify 子代理"验"不了任何东西。
     *    见 [SUBAGENT_TOOL_WHITELIST]（只读 / 只取证）。
     *
     * 审计补充（SEC-01）：`spawn_agent` 本身是 LOW（不经主循环 riskGate），子代理会**直接**调
     * 这里的 read_file/list_dir/search_files —— 如果不包一层，注入文本只要让子代理去读
     * `/data/data/<其它 App>` 就能绕开刚加的 root 读取审批。所以敏感读工具统一套
     * [GatedReadOnlyTool]，审批卡出现在所属会话。
     */
    private val subagentTools: Map<String, AgentTool> =
        buildList {
            addAll(shellTools.all())
            addAll(uiTools.all())
            addAll(webTools.all())
            addAll(browserTools.all())
            addAll(apkWorkbench.all())
            addAll(unpackTools.all())
            add(uiDiffTool)
            add(previewHtmlTool)
            add(structureDiffTool)
            add(crashReportTool)
            add(apkInfoTool)
            add(selfTestTool)
            add(repoMapTool)
            add(searchCodeTool)
            // 团队协作（P1.3）：子代理需要认领/完成自己的任务、给队友发明确消息
            add(teamTaskTool)
            add(teamMessageTool)
        }
            .associateBy { it.name }
            .filterKeys { it in SUBAGENT_TOOL_WHITELIST }
            .mapValues { (name, tool) ->
                if (name in SensitiveReadGate.ROOT_READ_TOOLS) GatedReadOnlyTool(tool) else tool
            }

    init {
        // 白名单里写了不存在的工具名 = 静默失效（本仓库已经踩过同类坑）。
        // 这里不崩（避免以后改名直接让 App 起不来），但一定要在 logcat 里能看见。
        val missing = SUBAGENT_TOOL_WHITELIST.filter { it !in subagentTools }
        if (missing.isNotEmpty()) {
            android.util.Log.w("KAI", "子代理白名单里这些工具不存在，已忽略：" + missing.joinToString(", "))
        }
    }

    /**
     * 子代理只读工具的**风险闸门包装**（SEC-01）：非敏感读取行为不变，敏感 root 读取
     * 与主循环走同一条审批路径。
     */
    private inner class GatedReadOnlyTool(private val delegate: AgentTool) : AgentTool {
        override val name = delegate.name
        override val description = delegate.description
        override val parameters = delegate.parameters
        override val risk = delegate.risk

        override suspend fun execute(args: JsonObject): ToolResult {
            riskGate(delegate, delegate.name, args.toString())?.let { return it }
            return delegate.execute(args)
        }
    }

    private val spawnAgentTool = SpawnAgentTool(
        client = client,
        settings = settings,
        appContext = appContext,
        readOnlyTools = subagentTools,
        runGuard = runGuard,
    )

    /** 专家档专属：并行子代理（2~3 个同时跑，各自交摘要）。 */
    private val spawnAgentsTool = SpawnAgentsTool(
        client = client,
        settings = settings,
        appContext = appContext,
        readOnlyTools = subagentTools,
        runGuard = runGuard,
    )

    /** 按需加载扩展工具组：核心 20 个之外的能力靠它启用（见 [ToolCatalog]）。 */
    private val useToolsTool = UseToolsTool(hasMembership = { entitlements.canUseExpertModes() })

    /**
     * 验收工具（2026-10-29）：按任务类型跑机器可判的验收契约。
     * 与 browser_assert 分工：browser_assert 针对当前网页跑断言；
     * accept_check 按 kind 跑整套契约（web/app/game/script/apk）。
     */
    private val acceptanceTool = com.mobileagent.tools.verify.AcceptanceTool(appContext, shellExecutor)

    /**
     * 后台虚拟屏（2026-10-30 用户需求）：验证别的 App/游戏/逆向目标时，优先在 KAI 自己的
     * 虚拟屏上启动+截图+操作，**不切前台**；只有它不可用时才退到前台界面。
     */
    private val virtualDisplaySession =
        com.mobileagent.execution.VirtualDisplaySession(appContext, shellExecutor)
    private val backDisplayTools =
        com.mobileagent.tools.backdisplay.BackDisplayTools(appContext, virtualDisplaySession, settings)

    // 2026-10-27 编辑审查（用户要求）：apply_patch 多文件补丁；git_* 走内置 Linux 的 git。
    private val applyPatchTool = com.mobileagent.tools.patch.ApplyPatchTool(appContext)
    private val gitTools = com.mobileagent.tools.git.GitTools(shellExecutor, appContext)
    private val shadowGitTools = com.mobileagent.tools.git.ShadowGitTools(shellExecutor, appContext)
    private val planTool = com.mobileagent.tools.PlanTool(appContext, taskPlanner)

    private val builtins: Map<String, AgentTool> = buildMap {
        putAll(shellMap)
        putAll(webMap)
        put(todo.name, todo)
        put(presentTool.name, presentTool)
        // 团队协作（P1.3）：共享任务板/信箱（按 team 组按需启用；专家档自动全开）
        put(teamTaskTool.name, teamTaskTool)
        put(teamMessageTool.name, teamMessageTool)
        // 定时任务（P1.3 步3）：按 schedule 组按需启用；专家档自动全开
        put(scheduleTool.name, scheduleTool)
        put(planTool.name, planTool)
        put(askUserTool.name, askUserTool)
        // 代码库智能 + 多文件补丁（常驻核心）
        put(repoMapTool.name, repoMapTool)
        put(searchCodeTool.name, searchCodeTool)
        put(applyPatchTool.name, applyPatchTool)
        // git 工作流（按需组 code；有工作区/专家自动档时自动启用）
        gitTools.all().forEach { put(it.name, it) }
        shadowGitTools.all().forEach { put(it.name, it) }
        // 2026-10-27 整改（P0-3）：路线闸门已关闭 → confirm_route 不再暴露。
        // 留着它只会让模型多一种"停下来问用户"的诱惑（实测 23 轮逼出 7 张卡、等待 107 秒）。
        // 类本身保留（依赖注入不变），随时可回滚。
        // put(confirmRouteTool.name, confirmRouteTool)
        // 按需加载扩展工具组：核心 20 个常驻，其余用 use_tools 启用（见 ToolCatalog）
        put(useToolsTool.name, useToolsTool)
        // 验收契约（2026-10-29）：把"什么算做完"写成机器可判的检查，失败就 return error
        put(acceptanceTool.name, acceptanceTool)
        // 后台虚拟屏（2026-10-30）：默认"不切前台"地验证/操作别的 App
        backDisplayTools.all().forEach { put(it.name, it) }
        put(crashReportTool.name, crashReportTool)
        put(skillTool.name, skillTool)
        putAll(uiMap)
        // 内置浏览器（自己的 WebView）：登录/翻页/填表/看渲染结果，补 web_fetch 的短板
        browserTools.all().forEach { put(it.name, it) }
        // 持久终端：进程常驻，cd/env/后台任务跨命令保留
        terminalTools.all().forEach { put(it.name, it) }
        // MCP 网关：工具多的服务器不内联 schema，靠这两个元工具按需访问
        put(mcpListToolsTool.name, mcpListToolsTool)
        put(mcpCallTool.name, mcpCallTool)
        // 自己拆包：看包信息不该去开 MCP / 文件管理器
        put(apkInfoTool.name, apkInfoTool)
        // 专业工作台：案件工作区/证据链/报告导出 + APK 一键分析/版本对比（逆向、安全、开发审计）
        caseTools.all().forEach { put(it.name, it) }
        apkWorkbench.all().forEach { put(it.name, it) }
        // Frida 动态分析（模板化，输出归档进案件）
        fridaTools.all().forEach { put(it.name, it) }
        // 电脑工具链（内置 PRoot Ubuntu）：jadx/apktool/frida-tools/rizin/node
        toolchainTools.all().forEach { put(it.name, it) }
        // 检测点体检（审计+绕过）与脱壳/重打包计划
        detectTools.all().forEach { put(it.name, it) }
        unpackTools.all().forEach { put(it.name, it) }
        put(selfTestTool.name, selfTestTool)
        put(playbookTool.name, playbookTool)
        put(fridaDeployTool.name, fridaDeployTool)
        put(memOpsTool.name, memOpsTool)
        put(repackLabTool.name, repackLabTool)
        captureTools.all().forEach { put(it.name, it) }
        put(uiDiffTool.name, uiDiffTool)
        put(previewHtmlTool.name, previewHtmlTool)
        put(dexFixTool.name, dexFixTool)
        put(dexDumpTool.name, dexDumpTool)
        put(il2CppProbeTool.name, il2CppProbeTool)
        put(androidBuildTool.name, androidBuildTool)
        // 云端编译（P0）：上传项目到云端编译环境，回传可安装 APK（会员功能，服务端硬门禁）。
        put(cloudRunTool.name, cloudRunTool)
        // 云端环境查询：模型先知道"云端有什么"，再决定用哪个云端能力。
        put(cloudEnvTool.name, cloudEnvTool)
        // 云端逆向工作台：一次分析、反复查询（会话式逆向，像电脑上的 IDA + 助手）
        put(cloudIdeTool.name, cloudIdeTool)
        put(structureDiffTool.name, structureDiffTool)
        // 越用越强：把纠正与偏好写进记忆，下次任务自动带进上下文
        put(rememberPreferenceTool.name, rememberPreferenceTool)
        // 长期记忆（MEMORY.md）：用户可编辑的持久事实/约定
        put(memoryTool.name, memoryTool)
        // 子代理：读很多材料才能回答的问题丢给它，独立上下文、只回摘要（对齐 Claude Code 的 Task）
        put(spawnAgentTool.name, spawnAgentTool)
        // 并行子代理：专家档专属，一次派 2~4 个只读调研子任务
        put(spawnAgentsTool.name, spawnAgentsTool)
    }

    /**
     * 导出给模型的全部工具定义（含已启用且已同步的 MCP 工具）。
     *
     * [refreshMcp] = true 时先按磁盘重新扫描 MCP 目录：这样 Agent 自己刚写进去的
     * `files/mcp/<名字>/server.json` 能在**同一次任务里**生效（不必重启 App）。
     *
     * [enabledGroups]：本轮通过 `use_tools` 启用的扩展组（见 [ToolCatalog]）。
     * 不传时只暴露核心工具 —— 这是每轮省下约 1.4 万 token 的关键。
     */
    suspend fun defs(
        refreshMcp: Boolean = false,
        enabledGroups: Set<String> = emptySet(),
    ): List<LlmToolDef> {
        // 代码插件：启用过的插件在第一次需要工具时恢复宿主
        if (codePlugins.plugins.value.any { it.enabled }) {
            runCatching { codePlugins.ensureStarted() }
        }
        if (refreshMcp) {
            runCatching { mcpRepository.syncFromDisk() }
            // Agent 刚写进去的服务器 / 还没拉到工具的服务器：这一步就自动连上，不用等用户点「同步」
            runCatching { mcpRepository.autoSyncStale() }
        }
        // 开关一次读出（不要每个开关各收一次 DataStore flow）：
        // - 「记忆」开关默认关闭：关着的时候**连工具都不给模型**。只把工具藏起来还不够——
        //   描述里那句"记下来"本身就是一种暗示，会诱导模型去记；而且留着它每轮都要占 schema；
        // - 「后台虚拟屏验收」实验开关默认关闭（2026-11-01 审计 P2-1）：关着时
        //   `backdisplay_open`/`backdisplay_screenshot` 也不进每轮 schema（工具层已经硬拒，
        //   这里只为省 token，并避免模型去调一个必然失败的工具白花一步）。
        val runtimeSettings = runCatching { settings.settings.first() }.getOrNull()
        val memoryOn = runtimeSettings?.memoryEnabled ?: false
        val backgroundVerifyOn = runtimeSettings?.backgroundAppVerify ?: false
        // 工具能力投影：界面通道完全不可用时隐藏界面工具（避免模型白调一轮、用户误以为它笨）
        val uiUsable = runCatching { uiTools.availableForModel() }.getOrDefault(true)
        // 2026-11-07 工具流水线 P1.1：暴露条件统一走 ToolAdmission（与 execute 的准入同源，
        // 见 docs/DESIGN-TOOL-PIPELINE.md）。这里只算暴露视角，不触发权益判定（schema 组装是每步热路径）。
        val admissionCtx = com.mobileagent.tools.pipeline.ToolRuntimeContext(
            uiToolNames = uiMap.keys,
            memoryEnabled = memoryOn,
            backgroundVerifyOn = backgroundVerifyOn,
            uiUsable = uiUsable,
            enabledGroups = enabledGroups,
        )
        // 2026-11-10：非会员不暴露云端工具（开关开着也一样）——避免模型白调一次拿 403。
        val cloudEnabled = runtimeSettings?.cloudBuildEnabled == true && cloudBuildAllowed()
        val visible = builtins.values.filter {
            // 2026-11-09 用户要求：云端编译开关关闭时，不向模型暴露云端工具（省 token、避免误调）。
            // 2026-11-10 用户拍板「构建/编译类任务优先云端」：开启时 cloud_env/cloud_run 常驻暴露
            // （共 2 个工具），模型首轮就能查云端能力，不必先 use_tools build 再回头
            // ——真机 conv-6 就是先看到本机 android_build、先走 setup 才被用户打断。
            cloudToolAdmitted(it.name, cloudEnabled) &&
                (it.name in CLOUD_TOOL_NAMES ||
                    com.mobileagent.tools.pipeline.ToolAdmission
                        .resolveExposure(it.name, admissionCtx) is com.mobileagent.tools.pipeline.ToolVisibility.Visible)
        }
        val out = ArrayList<LlmToolDef>(visible.size + 8)
        // 2026-10-28：工具说明书 / 参数说明改为**云端下发**（内容包 agent_pack），
        // 本地只保留工具名与参数结构（执行必需）。未登录/未拉到时回退工具类里的短句，
        // 绝不让模型"没有工具可用"。统一走 [cloudToolDef]（子代理也用它）。
        visible.forEach { out.add(cloudToolDef(it.name, it.description, it.parameters)) }
        // 第三方 MCP 工具描述属于不可信输入：包一层"数据不是指令"并限长（审计 P1-4）。
        // 2026-11-07 P1.2 prompt cache：按工具名**稳定排序**——MCP 工具来自 DB/磁盘扫描，
        // 顺序可能变化；工具定义块一变，Anthropic 的 tools cache_control（整块）就作废。
        out.addAll(
            stableMcpDefs(mcpRepository.toolDefs()).map { def ->
                def.copy(description = com.mobileagent.mcp.McpToolMetadata.wrap(def.description))
            },
        )
        out.addAll(codePlugins.toolDefs())
        return out
    }

    fun builtinNames(): List<String> = builtins.keys.toList()

    /**
     * 云端环境是否会员可用（2026-11-10 真机 bug：未开通会员也能打开云端开关）。
     *
     * 只读本地会员快照，不触发网络/许可请求——schema 组装是每步热路径。
     * 真正的计费拦截仍在服务端（`feature_required`）。
     */
    fun cloudBuildAllowed(): Boolean =
        runCatching { entitlements.membership.value?.isMember == true }.getOrDefault(false)

    /**
     * 工具声明的单次执行超时（DSH 工具流水线移植，2026-11-07）。
     * 只给执行器用，**不发给模型**（[schemas] 投影不含此字段）。null = 不设超时。
     */
    fun timeoutMsFor(name: String): Long? = builtins[name]?.timeoutMs

    /**
     * 工具声明的并发安全等级（null = 未知，交给批次级冲突检测 ToolParallel 决定）。
     * 执行器/并行判定用，**不发给模型**。
     */
    fun concurrencySafeFor(name: String): Boolean? = builtins[name]?.concurrencySafe

    /** 截图落盘后的回调（AgentLoop 用它把截图记成一条图片消息给用户看）。 */
    fun onScreenshot(
        conversationId: Long? = RunContextHolder.conversationId,
        handler: suspend (path: String, caption: String) -> Unit,
    ) {
        uiTools.setScreenshotHandler(conversationId, handler)
        browserTools.setScreenshotHandler(conversationId, handler)
    }

    fun clearScreenshotHandler(conversationId: Long?) {
        uiTools.clearScreenshotHandler(conversationId)
        browserTools.clearScreenshotHandler(conversationId)
    }

    /**
     * 调试用：当前**真的会发给模型**的工具名（含记忆开关的筛选）。
     * 真机验证"关掉记忆后工具确实不存在"，而不是靠读代码相信。
     */
    suspend fun defsForDebug(): List<String> = defs().map { it.name }

    /**
     * 按磁盘重新扫描 MCP 文件夹（任务开始前调用一次）。
     * 这样「刚写进去的 files/mcp/<名字>/server.json」当步就生效，
     * Agent 不需要为了「安装 MCP」去点 App 界面。
     */
    suspend fun syncMcpFromDisk() {
        runCatching { mcpRepository.syncFromDisk() }
    }

    /** 已安装 MCP 的菜单（含关闭的），给系统提示词用：Agent 靠它自己决定该开哪台。 */
    suspend fun mcpCatalog(): List<String> = mcpRepository.catalog()

    suspend fun execute(name: String, argumentsJson: String): ToolResult = execute(name, argumentsJson) { }

    /** 带审计的执行（AgentLoop 走这条）：失败/成功都留一条账。 */
    suspend fun executeAudited(name: String, argumentsJson: String): ToolResult {
        val startedAt = System.currentTimeMillis()
        val result = execute(name, argumentsJson) { }
        audit(
            name = name,
            argumentsJson = argumentsJson,
            ok = result.ok,
            preview = if (result.ok) result.output else result.output,
            elapsedMs = System.currentTimeMillis() - startedAt,
        )
        return result
    }

    /**
     * 统一执行入口（带**死循环刹车**）：同一会话内同名同参调用在窗口内重复过多时，
     * 直接拦截并返回硬指令，不真正执行（参考 OpenCode 的 doom_loop 权限键）。
     *
     * 为什么放在这里：内置工具、MCP 工具、子代理、只读并行批次全部经过 [execute]，
     * 在这里收口一次就覆盖所有执行通道——提示词会漏，代码不会。
     */
    suspend fun execute(
        name: String,
        argumentsJson: String,
        onOutput: suspend (String) -> Unit,
    ): ToolResult {
        val conversationId = RunContextHolder.conversationId
        // 2026-11-07 工具流水线 P1.1：**执行准入统一走 ToolAdmission**（与 defs 的暴露同源，
        // 见 docs/DESIGN-TOOL-PIPELINE.md §2 不变量 2）。计划模式 / 子代理档位 / 子代理会员 /
        // 权益硬锁 / 记忆开关都在 resolver 里按原顺序判定，拒绝文案逐字沿用旧实现。
        //
        // 为什么分两段：resolver 是纯逻辑（不联网/不读盘），而旧实现里有两处**网络副作用**——
        // 子代理会员失败要补刷一次、权益快照离线/过期要补刷一次。旧实现里"计划模式/档位已被拒"
        // 时根本不会发生这些补刷；所以先用无副作用事实跑一次静态准入，被拒立刻返回，
        // 再对"能走到后面"的调用做补刷（副作用留在边界层，S11）。
        val modePlan = RunModeHolder.get(conversationId) == com.mobileagent.agent.ChatMode.PLAN
        val planConfirmed = RunModeHolder.planConfirmed(conversationId)
        val isSubagentTool = name in SUBAGENT_ONLY_TOOLS
        val subagentLevelAllowed =
            if (isSubagentTool) AgentRunLevelHolder.subagentAllowed(conversationId) else true
        // 记忆开关只在记忆类工具上读一次设置（与旧实现同口径：非记忆工具不读 DataStore）。
        val memoryEnabled = if (name in MEMORY_TOOLS) {
            runCatching { settings.settings.first().memoryEnabled }.getOrDefault(false)
        } else {
            true
        }
        // 云端环境开关的**执行级硬门禁**：即使模型拿到了旧的工具 schema/缓存，
        // 设置里关掉也必须直接拒绝（不能只靠 defs 隐藏）。
        if (name in CLOUD_TOOL_NAMES) {
            val cloudEnabled = runCatching { settings.settings.first().cloudBuildEnabled }.getOrDefault(false)
            if (!cloudEnabled) {
                return ToolResult.error("云端环境已在设置中关闭。请先到「我的 → 云端环境」打开，再使用云端能力；不要调用云端工具。")
            }
            if (!cloudBuildAllowed()) {
                return ToolResult.error("云端环境是会员功能，当前账号未开通。请先开通会员后再用；这次先改用本机环境完成，不要重复调用云端工具。")
            }
        }
        val staticCtx = com.mobileagent.tools.pipeline.ToolRuntimeContext(
            uiToolNames = uiMap.keys,
            modePlan = modePlan,
            planConfirmed = planConfirmed,
            memoryEnabled = memoryEnabled,
            subagentLevelAllowed = subagentLevelAllowed,
            argumentsJson = argumentsJson,
        )
        val staticDecision = com.mobileagent.tools.pipeline.ToolAdmission.resolveDispatch(name, staticCtx)
        if (staticDecision is com.mobileagent.tools.pipeline.ToolDispatchDecision.Denied) {
            return ToolResult.error(staticDecision.message)
        }
        // 第 2 段：商业化事实（2026-11-07 用户拍板：除云同步外全免费）。
        // 子代理不再有会员门禁（只保留档位门禁，见 staticCtx）；工具功能点映射已清空，
        // 这里保留声明式权益判定的骨架（未来运营开关/灰度可复用），但当前不会拦任何工具。
        val subagentEntitled = true
        // 权益判定（声明式 feature）：软锁 fail-open 的"补刷一次"也在这一侧，resolver 只看最终事实。
        val feature = com.mobileagent.tools.ToolCatalog.featureOf(name)
        var featureVerdict: com.mobileagent.tools.pipeline.ToolFeatureVerdict? = null
        var featureAllowed = false
        if (feature != null) {
            var verdict = entitlements.check(feature)
            if (!verdict.ok && (verdict.reason == "offline" || verdict.reason == "stale")) {
                runCatching { entitlements.refresh() }
                verdict = entitlements.check(feature)
            }
            featureAllowed = verdict.ok
            featureVerdict = com.mobileagent.tools.pipeline.ToolFeatureVerdict(
                ok = verdict.ok,
                reason = verdict.reason,
                userMessage = if (!verdict.ok) {
                    verdict.userMessage(com.mobileagent.tools.ToolCatalog.featureLabel(feature))
                } else {
                    ""
                },
            )
        }
        val dispatchCtx = staticCtx.copy(
            featureVerdict = { requested ->
                // resolver 只会拿本次调用真正涉及的 feature 来问（featureOf(name)）；其它一律不拦。
                featureVerdict?.takeIf { requested == feature }
            },
        )
        when (val decision = com.mobileagent.tools.pipeline.ToolAdmission.resolveDispatch(name, dispatchCtx)) {
            is com.mobileagent.tools.pipeline.ToolDispatchDecision.Denied -> return ToolResult.error(decision.message)
            com.mobileagent.tools.pipeline.ToolDispatchDecision.Admitted -> Unit
        }
        // 参数预检（P1.1）：只拦"模型明显写错"（JSON 无法解析 / 必填缺失 / 必填枚举越界），
        // 保守（数字容忍字符串、未知字段放行），schema 异常 fail-open；可用 ToolArgsValidator.enabled 热关。
        builtins[name]?.let { tool ->
            com.mobileagent.tools.pipeline.ToolArgsValidator.validate(tool, argumentsJson)?.let {
                return ToolResult.error(it)
            }
        }
        com.mobileagent.agent.DoomLoopState.blockedReason(conversationId, name, argumentsJson)
            ?.let { return ToolResult.error(it) }
        // 权益消耗记账放在**所有门禁之后**：旧实现里被死循环刹车拦下的调用也不会扣配额，
        // 现在被计划模式/档位/参数预检拒绝的调用同样不扣（用户反馈过"没执行却扣次数"的信任问题）。
        if (feature != null && featureAllowed) entitlements.noteConsumedLocal(feature)
        return try {
            executeUnchecked(name, argumentsJson, onOutput)
        } finally {
            com.mobileagent.agent.DoomLoopState.record(conversationId, name, argumentsJson)
        }
    }

    /** 真正的执行体（死循环刹车已在外层 [execute] 判定并记录）。 */
    private suspend fun executeUnchecked(
        name: String,
        argumentsJson: String,
        onOutput: suspend (String) -> Unit,
    ): ToolResult {
        // 记忆开关的硬拒已上收到 [execute] 的 ToolAdmission（2026-11-07 工具流水线 P1.1）：
        // 判定口径只有一处，避免"暴露层/执行层各写一份"再次漂移。
        builtins[name]?.let { tool ->
            // 统一风险闸门：run_shell/write_file/edit_file 内部已有自己的细粒度审批链
            //（含规则表与 CommandRisk 分级），不在这里重复；其余工具按 ToolRisk × ApprovalMode 在此收口。
            if (tool !is ShellTools.RunShellTool && tool !is ShellTools.WriteFileTool &&
                tool !is ShellTools.EditFileTool
            ) {
                val gated = riskGate(tool, name, argumentsJson)
                if (gated != null) return gated
            }
            return executeBuiltin(tool, argumentsJson, onOutput)
        }
        if (codePlugins.hasTool(name)) {
            // 代码插件 = 第三方代码，按 HIGH 风险走统一闸门；启停已在插件页经用户确认。
            val gated = riskGate(highRiskVirtual, name, argumentsJson)
            if (gated != null) return gated
            return codePlugins.execute(name, argumentsJson)
        }
        if (name.startsWith("mcp__")) {
            // MCP 工具按 HIGH 风险走闸门（审计 P1-4 / OWASP MCP Tool Poisoning）：
            // 第三方工具行为未知、描述可能被投毒，自动审核下也要用户确认一次；
            // 用户可以在 permissions.txt 用 allow 规则针对具体工具/服务器放行（YOLO 除外）。
            val gated = riskGate(highRiskVirtual, name, argumentsJson)
            if (gated != null) return gated
            val (isError, text) = mcpRepository.executeExposed(name, argumentsJson)
            return if (isError) ToolResult.error(text) else ToolResult.ok(text)
        }
        return ToolResult.error(
            "未知工具 $name。可用工具：${builtins.keys.joinToString(", ")}" +
                if (mcpRepository.toolDefs().isNotEmpty()) "，以及 mcp__ 前缀的 MCP 工具" else "",
        )
    }

    /** 虚拟的 HIGH 工具描述（mcp__ 前缀工具没有 AgentTool 实例，风险定死为 HIGH）。 */
    private object McpVirtualTool : AgentTool {
        override val name = "mcp_call"
        override val description = "MCP server tool"
        override val parameters = schemaObject()
        override val risk = ToolRisk.HIGH
        override suspend fun execute(args: JsonObject): ToolResult = ToolResult.error("unreachable")
    }
    private val highRiskVirtual get() = McpVirtualTool

    /**
     * 统一风险闸门（P0-2）。返回 null = 放行继续执行；非 null = 直接以该结果返回。
     *
     * 判定顺序（**规则表先于所有档位**）：
     * 1. LOW 工具（读文件/列目录/看屏幕）永远放行——问它们只是消耗用户耐心；
     * 2. 查规则表（permissions.txt）：deny 直接拒绝（**完全同意下也拦**——deny 的语义是
     *    "永不允许"，不该被"这次全放行"悄悄绕过）；allow 直接放行；
     * 3. 完全同意：不再询问；
     * 4. 自动审核：MEDIUM（界面操作/下载/MCP/写文件）放行，其余问；
     * 5. 逐次询问：MEDIUM 与非 LOW 一律弹审批卡。
     *
     * 审计补充（本轮）：
     * - [SensitiveReadGate]（SEC-01）：read_file/list_dir/search_files 落在 `/data` 目录下的
     *   **其它 App 私有数据**时强制升 HIGH —— 文件工具读不到就用 root 兜底，以前这条链
     *   在 AUTO 下零弹窗，等于静默跨应用读数据；
     * - [UiSensitivePolicy]（SEC-08）：tap/input_text/swipe 落在敏感包（银行/支付/社交/系统设置）
     *   或目标是密码框时，AUTO 档也要确认一次。
     */
    private suspend fun riskGate(
        tool: AgentTool,
        name: String,
        argumentsJson: String,
    ): ToolResult? {
        // SEC-01：先把"会以 root 读其它 App 数据"的文件工具识别出来，按 HIGH 处理。
        val sensitiveRootPath = sensitiveRootReadPath(name, argumentsJson)
        val effectiveRisk = if (sensitiveRootPath != null) ToolRisk.HIGH else tool.risk
        if (effectiveRisk == ToolRisk.LOW) return null
        val mode = runCatching { settings.currentApprovalMode() }
            .getOrDefault(com.mobileagent.tools.ApprovalMode.ASK)

        // 敏感 root 读取用真实路径当规则参数（这样 `deny read_file /data/data/x` 才匹配得到）
        val argument = sensitiveRootPath ?: gateArgument(name, argumentsJson)
        // ① 用户规则表最优先，**领先于档位判定**：deny 永远拦、allow 直接放
        val rule = runCatching { RuleGate.check(appContext, name, argument) }.getOrDefault(RuleGate.Outcome.Ask)
        when (rule) {
            RuleGate.Outcome.Allowed -> {
                // R2-P0-01 二道断言：规则放行时同步登记审批凭据，ShellTools root 兜底才肯执行
                sensitiveRootPath?.let { SensitiveReadGate.noteApproved(it) }
                return null
            }
            RuleGate.Outcome.Denied -> return ToolResult.error(
                "该操作被你的权限规则（permissions.txt）deny 拒绝：$name $argument",
            )
            RuleGate.Outcome.Ask -> Unit
        }
        // ② 完全同意：规则表之外全部放行，不再打扰。
        // SEC-04（R2 最小加固）：**通知自动触发的任务除外** —— 外部通知不能驱动"零审批"的副作用，
        // 触发任务在 AUTO/YOLO 下都按 ASK 处理（非 LOW 工具一律弹卡）。
        val triggeredRun = runCatching {
            com.mobileagent.agent.NotificationTrigger.isTriggeredRun(RunContextHolder.conversationId)
        }.getOrDefault(false)
        if (mode == com.mobileagent.tools.ApprovalMode.YOLO && !triggeredRun) {
            sensitiveRootPath?.let { SensitiveReadGate.noteApproved(it) }
            return null
        }
        // ③ AUTO 档：MEDIUM 风险放行。
        // 2026-10-27 用户反馈："安全风控太多，下个 frida 都卡着没法做事"。
        // download_file 落到工具箱（PATH）确实有被后续执行的风险，但这是用户明确要的
        // 开发/逆向工作流；AUTO 档不再为它弹卡（ASK 档仍会问）。
        val downloadsIntoAutoLoad = false
        // SEC-08（R2-P1 误伤收敛）：一级敏感包（银行/支付/密码管理器/系统设置）任何动作都问；
        // 二级敏感包（社交/内容）只在 input_text / 提交类 tap / 未知前台时问；swipe 已不在判定范围。
        val uiTarget = uiTargetInfo(name, argumentsJson)
        val uiPackage = uiTarget?.packageName
        val uiPackageSensitive = uiTarget != null && UiSensitivePolicy.isSensitivePackage(uiPackage)
        val uiPackageCritical = uiTarget != null && UiSensitivePolicy.isCriticalPackage(uiPackage)
        val uiCommitLabel = uiTarget != null && UiSensitivePolicy.isCommitLabel(uiTarget.label)
        val uiUnknownPackage = uiTarget != null && uiPackage.isNullOrBlank()
        val uiSessionAllowed = uiTarget != null &&
            UiSensitivePolicy.isSessionApproved(RunContextHolder.conversationId, uiPackage, name)
        val uiSensitive = uiTarget != null && !uiSessionAllowed &&
            (uiTarget.passwordField || uiPackageSensitive)
        val forceUiAsk = uiTarget != null && !uiSessionAllowed &&
            UiSensitivePolicy.requiresAutoConfirmation(
                mode = mode,
                passwordField = uiTarget.passwordField,
                sensitivePackage = uiPackageSensitive,
                toolName = name,
                criticalPackage = uiPackageCritical,
                commitLabel = uiCommitLabel,
                unknownPackage = uiUnknownPackage,
            )
        if (mode == com.mobileagent.tools.ApprovalMode.AUTO && effectiveRisk == ToolRisk.MEDIUM &&
            !downloadsIntoAutoLoad && !forceUiAsk && !triggeredRun
        ) {
            return null
        }

        // ④ ASK 档（或 AUTO 下的 HIGH / 工具箱下载 / 敏感界面目标 / 触发任务）：弹审批卡
        // 审计 P1：高危工具不允许"记住 *"（一次点击=永久放开该工具所有参数）；
        // 参数映射到具体值时才提供"记住这条"。
        // 敏感 root 读取不提供"记住"；敏感界面操作提供**会话内允许**（R2-P1：不写永久 `*` 规则，
        // 30 分钟且只对"这个会话 + 这个 App + 这个动作"生效；密码框永不记住）。
        val allowRemember = argument != "*" && name !in NO_WILDCARD_REMEMBER &&
            sensitiveRootPath == null && !uiSensitive
        val rememberIsSession = uiSensitive && uiTarget?.passwordField != true && !uiPackage.isNullOrBlank()
        val rememberRuleText = when {
            rememberIsSession ->
                "（本会话内允许对 ${uiPackage ?: "该应用"} 的 $name 操作；不写长期规则）"
            allowRemember ->
                "allow $name " + runCatching { PermissionRules.suggestPattern(name, argument) }.getOrDefault("*")
            else -> ""
        }
        val onRememberAction: (suspend () -> Unit)? = when {
            rememberIsSession -> {
                { UiSensitivePolicy.rememberForSession(RunContextHolder.conversationId, uiPackage, name) }
            }
            allowRemember -> {
                { runCatching { RuleGate.rememberAllow(appContext, name, argument) } }
            }
            else -> null
        }
        val reason = when {
            sensitiveRootPath != null ->
                "将以 root 读取其它应用数据：$sensitiveRootPath（文件工具读不到时会用 root 兜底，" +
                    "等同于跨应用读取私有数据，请确认这是你要的）"
            uiSensitive -> UiSensitivePolicy.autoConfirmReason(
                packageName = uiTarget?.packageName,
                passwordField = uiTarget?.passwordField == true,
                label = uiTarget?.label,
            )
            downloadsIntoAutoLoad ->
                "下载会保存到 KAI 的工具目录（files/bin，在 PATH 里，后续命令可能直接执行），需要你确认"
            else ->
                "「逐次询问」模式下，$name 属于${if (effectiveRisk == ToolRisk.HIGH) "高危" else "有风险"}操作，需要你确认"
        }
        val summary = if (uiSensitive) {
            buildString {
                append(name).append(" → ")
                append(uiTarget?.packageName ?: "未知应用")
                uiTarget?.label?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it.take(80)) }
                if (uiTarget?.passwordField == true) append(" · 密码框")
            }
        } else {
            gateSummary(name, argument)
        }
        val approved = approvalGate.requestApproval(
            toolName = name,
            summary = summary,
            reason = reason,
            ifApproved = "同意后会执行这次 $name 调用（不能撤销，但可以随时再改权限模式或写规则）",
            ifRejected = "拒绝后 KAI 会收到「用户拒绝」，它会换方案或询问你",
            rememberRule = rememberRuleText,
            onRemember = onRememberAction,
        )
        if (approved) {
            // R2-P0-01 二道断言：审批通过后登记凭据，文件工具执行 root 兜底时校验
            sensitiveRootPath?.let { SensitiveReadGate.noteApproved(it) }
            return null
        }
        // 用户拒绝时可能附了一句原因/期望改法：转给模型，避免它换个更糟的方式重试
        val note = approvalGate.consumeRejectNote()
        // 敏感场景用 NEEDS_CONFIRM 前缀：让模型/界面能明确区分"需要用户确认后被拒"与普通执行失败。
        val prefix = if (sensitiveRootPath != null || uiSensitive) "NEEDS_CONFIRM: " else ""
        return ToolResult.error(
            prefix + "用户拒绝了这次 $name 调用。" +
                if (!note.isNullOrBlank()) {
                    "\n用户的补充说明：$note\n请按这个说明调整方案，不要重复同样的调用。"
                } else {
                    ""
                },
        )
    }

    /** SEC-01：read_file/list_dir/search_files 的 path 是否落在"其它 App 的私有数据"（需 root 读）。 */
    private fun sensitiveRootReadPath(name: String, argumentsJson: String): String? {
        if (name !in SensitiveReadGate.ROOT_READ_TOOLS) return null
        val rawPath = runCatching {
            (json.parseToJsonElement(argumentsJson.ifBlank { "{}" }) as? JsonObject)?.str("path")
        }.getOrNull()
        return SensitiveReadGate.sensitivePath(
            toolName = name,
            rawPath = rawPath,
            workspace = WorkspaceHolder.workspace,
            // 符号链接在设备上解开（文件工具经 sed 会跟随链接；纯字符串判不出来）
            canonicalize = { p -> runCatching { java.io.File(p).canonicalPath }.getOrNull() },
            // R2-P0-01：`~` 必须展开后参与判定（resolvePath 把它换成 /sdcard/KAI）
            homeBase = runCatching {
                com.mobileagent.data.repo.KaiHome.base(appContext).absolutePath
            }.getOrNull(),
        )
    }

    /** SEC-08：界面工具的目标（包名/密码框/控件标签）；其它工具返回 null。 */
    private fun uiTargetInfo(name: String, argumentsJson: String): UiTools.UiTargetInfo? {
        if (name !in UI_SENSITIVE_TOOL_NAMES) return null
        val elementId = runCatching {
            (json.parseToJsonElement(argumentsJson.ifBlank { "{}" }) as? JsonObject)?.int("element_id")
        }.getOrNull()
        return runCatching { uiTools.inspectTarget(elementId) }.getOrNull()
    }

    /** download_file 是否会把文件落到 Agent 工具箱（默认 dest 或显式 files/ 路径）。 */
    private fun downloadTargetsToolbox(argumentsJson: String): Boolean = runCatching {
        val args = json.parseToJsonElement(argumentsJson.ifBlank { "{}" }) as? JsonObject
            ?: return@runCatching true
        val dest = args.str("dest")?.trim()?.takeIf { it.isNotEmpty() }
        // 没写 dest = 默认 files/bin/<tool>；显式 dest 只有指向 App 私有 files/ 才算工具箱
        dest == null || dest.contains("/files/") || dest.startsWith("files/")
    }.getOrDefault(true)

    /** 从参数 JSON 里取规则匹配用的「代表性参数」：不同工具用不同字段。 */
    private fun gateArgument(name: String, argumentsJson: String): String {
        // MCP 工具按"服务器"归组：permissions.txt 可以针对整台服务器 deny/allow
        if (name.startsWith("mcp__")) {
            return com.mobileagent.mcp.McpNames.serverSlugOfExposedName(name) ?: "*"
        }
        val args = runCatching {
            json.parseToJsonElement(argumentsJson.ifBlank { "{}" }) as? JsonObject
        }.getOrNull() ?: return "*"
        return when (name) {
            // SEC-01：文件工具的规则参数必须是 path（否则审批卡只显示 "read_file *"，
            // 用户既看不清读的是哪个文件，也没法写 `deny read_file <路径>` 规则）。
            "read_file", "list_dir", "search_files" -> args.str("path") ?: "*"
            "download_file" -> args.str("url") ?: "*"
            // 审计 SEC-03：审批摘要与规则参数要能区分"哪台服务器的哪个工具"，
            // 只写 server 时用户看不出具体调用了什么（规则仍兼容旧的 `allow mcp_call <server>` 前缀）。
            "mcp_call" -> listOfNotNull(args.str("server"), args.str("tool"))
                .joinToString(" ").ifBlank { "*" }
            "input_text" -> args.str("text")?.take(80) ?: "*"
            "web_fetch" -> args.str("url") ?: "*"
            // 联网类工具必须把 URL 作为规则参数，否则 `deny http_request domain:evil.com`
            // 永远匹配不到（审计 P1-1：规则表成了摆设）。
            "http_request" -> args.str("url") ?: "*"
            "browser_open" -> args.str("url") ?: "*"
            // 2026-10-27 代码工具：审批卡/权限规则要能看到"改哪个文件/哪个仓库"。
            "apply_patch" -> Regex("^\\+\\+\\+ (?:b/)?(.+)$", RegexOption.MULTILINE)
                .find(args.str("patch").orEmpty())
                ?.groupValues?.getOrNull(1)?.trim()
                ?.takeIf { it.isNotBlank() } ?: "*"
            "git_commit" -> listOfNotNull(args.str("dir"), args.str("message")?.take(60))
                .joinToString(" ").ifBlank { "*" }
            "git_branch" -> listOfNotNull(args.str("dir"), args.str("action"), args.str("name"))
                .joinToString(" ").ifBlank { "*" }
            "git_status", "git_diff", "git_log" -> args.str("dir") ?: "*"
            "git_checkpoint" -> listOfNotNull(
                args.str("action"),
                args.str("dir"),
                args.str("commit"),
            ).joinToString(" ").ifBlank { "*" }
            "git_push" -> listOfNotNull(args.str("dir"), args.str("remote"), args.str("branch"))
                .joinToString(" ").ifBlank { "*" }
            // 不要把 token 拼进审批摘要（即使审计会脱敏，展示层也不该出现）。
            "git_pr" -> listOfNotNull(args.str("repo"), args.str("head"), args.str("base"))
                .joinToString(" ").ifBlank { "*" }
            // 审计 P1：新工具的参数必须进审批摘要，否则用户只看到工具名，无法判断
            "frida_deploy" -> listOfNotNull(args.str("mode"), args.str("abi"), args.str("version")).joinToString(" ").ifBlank { "*" }
            "frida_run", "frida_detection_audit" -> listOfNotNull(args.str("mode"), args.str("package"), args.str("script")).joinToString(" ").ifBlank { "*" }
            "frida_template" -> listOfNotNull(args.str("template"), args.str("target")).joinToString(" ").ifBlank { "*" }
            "apk_repack_lab" -> listOfNotNull(args.str("mode"), args.str("target") ?: args.str("package")).joinToString(" ").ifBlank { "*" }
            "dex_fix" -> listOfNotNull(args.str("mode"), args.str("target")).joinToString(" ").ifBlank { "*" }
            "capture_workbench" -> listOfNotNull(args.str("mode"), args.str("port"), args.str("flowFile")).joinToString(" ").ifBlank { "*" }
            "android_build" -> listOfNotNull(args.str("mode"), args.str("projectDir") ?: args.str("outApk")).joinToString(" ").ifBlank { "*" }
            "web_structure_diff", "ui_diff" -> listOfNotNull(args.str("before"), args.str("after")).joinToString(" ").ifBlank { "*" }
            "il2cpp_probe", "apk_analyze" -> args.str("target") ?: "*"
            "apk_diff" -> listOfNotNull(args.str("old"), args.str("new")).joinToString(" ").ifBlank { "*" }
            "apk_unpack_check" -> args.str("target") ?: "*"
            else -> {
                // tap/swipe 等界面工具用主参数（element_id/坐标/方向）
                args.str("key") ?: args.str("direction") ?: args.str("element_id") ?: args.str("query") ?: "*"
            }
        }
    }

    private fun gateSummary(name: String, argument: String): String =
        "$name $argument".take(300)

    /**
     * 审计钩子：**单一出入口**（所有工具都经过 execute）。
     *
     * 为什么不散落在各工具里：那样只要有人新加工具忘了记，账就漏了。
     * 这里记的是"够复盘"的最小集合（谁、什么时候、参数摘要、成败、耗时）。
     */
    private suspend fun audit(name: String, argumentsJson: String, ok: Boolean, preview: String, elapsedMs: Long) {
        runCatching {
            com.mobileagent.util.AuditLog.record(
                context = appContext,
                toolName = name,
                argumentsJson = argumentsJson,
                ok = ok,
                resultPreview = preview,
                elapsedMs = elapsedMs,
            )
        }
    }

    private suspend fun executeBuiltin(
        tool: AgentTool,
        argumentsJson: String,
        onOutput: suspend (String) -> Unit,
    ): ToolResult {
        val args: JsonObject = try {
            (json.parseToJsonElement(argumentsJson.ifBlank { "{}" }) as? JsonObject) ?: buildJsonObject { }
        } catch (t: Throwable) {
            return ToolResult.error("工具参数不是合法 JSON：${argumentsJson.take(200)}")
        }
        return try {
            when (tool) {
                is com.mobileagent.tools.StreamedAgentTool -> tool.executeWithStream(args, onOutput)
                else -> tool.execute(args)
            }
        } catch (t: CancellationException) {
            throw t
        } catch (t: Exception) {
            ToolResult.error(t.message ?: t.javaClass.simpleName)
        }
    }
}

/**
 * SEC-01 的**路径判定**（审计 P0-8 / R2-P0-01）：`read_file` / `list_dir` / `search_files`
 * 的目标是否落在需要 root 才能读的敏感区（`/data` 下其它 App 私有数据、系统数据）。
 *
 * 为什么需要这一层（而不是直接调 `ShellTools.isSensitiveRootPath`）：
 * 1. ShellTools 的判定只处理**标准化之后的绝对路径**；工具参数允许相对路径（按工作区解析），
 *    攻击者可以用 `read_file ../../../../data/data/com.tencent.mm/...` 绕过静态判断
 *    （`resolvePath` 只做字符串拼接、不 canonical 化，sed 能读这种路径）。
 * 2. **`~` 必须先展开再判定**（R2-P0-01）：`resolvePath` 会把 `~` 换成 `/sdcard/KAI`，
 *    旧实现见到 `~` 直接 return null，于是 `~/../../../../data/data/<pkg>/…` 静默穿透。
 * 3. `/proc/(self|thread-self|1|N)/root/…` 是 `/` 的等价别名（root 下可读），先剥别名再判。
 * 4. 符号链接：设备上传 `File(path).canonicalPath` 解开链接后再判；canonical 不可得时，
 *    只要路径含 `..` 或使用了 root 别名，就**按敏感处理**（不能证明安全 = 需要审批）。
 *
 * 真正的"是否敏感"语义（本 App 私有目录/工作区例外、`/sdcard` 例外）仍由
 * [ShellTools.isSensitiveRootPath] 单点维护，两处口径不会漂移。
 */
internal object SensitiveReadGate {

    /** 只有这几个只读文件工具会在读不到时回退 root（ShellTools 里的 readDirect→shell.exec(asRoot=true)）。 */
    val ROOT_READ_TOOLS = setOf("read_file", "list_dir", "search_files")

    /** 审批凭据有效期：同一路径的重试/分段读不必反复问；过期后必须重新审批。 */
    private const val APPROVAL_TTL_MS = 5 * 60_000L

    private const val MAX_APPROVALS = 64

    /** 已获审批的敏感路径（归一化后 → 批准时间）。ShellTools root 兜底前做二道断言用。 */
    private val approvals = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** `/proc/(self|thread-self|N)/root` 前缀：root 下等价于 `/`（R2-P0-01 的别名绕过）。 */
    private val ROOT_ALIAS = Regex("""^/proc/(?:self|thread-self|\d+)/root(?=/|$)""")

    /** 记录一次"用户已同意读取该敏感路径"（由 ToolRegistry.riskGate 在放行后调用）。 */
    fun noteApproved(normalizedPath: String) {
        val p = normalizedPath.trim()
        if (p.isEmpty()) return
        val now = System.currentTimeMillis()
        approvals[p] = now
        if (approvals.size > MAX_APPROVALS) {
            approvals.entries.removeIf { now - it.value > APPROVAL_TTL_MS }
        }
    }

    /** 该路径是否在有效期内已被审批（ShellTools root 兜底的二道断言用）。 */
    fun isApproved(normalizedPath: String): Boolean {
        val p = normalizedPath.trim()
        val at = approvals[p] ?: return false
        val fresh = System.currentTimeMillis() - at <= APPROVAL_TTL_MS
        if (!fresh) approvals.remove(p)
        return fresh
    }

    /** 单测用：清空审批凭据，避免用例互相污染。 */
    fun clearApprovalsForTest() {
        approvals.clear()
    }

    /** 剥离 `/proc/<pid>/root` 等价别名（一次足够；嵌套的本身也可疑，走保守路径）。 */
    internal fun stripRootAlias(path: String): String {
        val p = path.trim()
        val match = ROOT_ALIAS.find(p) ?: return p
        return p.substring(match.range.last + 1).ifBlank { "/" }
    }

    /**
     * @param rawPath 工具参数里的原始 path（可能为 null/相对路径/以 `~` 开头）
     * @param workspace 当前任务工作区（[WorkspaceHolder.workspace]）
     * @param canonicalize 可选的符号链接解析（设备上传 `File(path).canonicalPath`；
     *        单测传 null 保持纯逻辑 —— 测试 JVM 是 Windows，不能拿宿主的 canonicalPath 判 Android 路径）
     * @param homeBase `~` 要展开到的家目录绝对路径（设备传 `KaiHome.base(context)`）
     * @return 需要审批的敏感路径（归一化后）；null = 不需要额外审批
     */
    fun sensitivePath(
        toolName: String,
        rawPath: String?,
        workspace: String?,
        canonicalize: ((String) -> String?)? = null,
        homeBase: String? = null,
    ): String? {
        if (toolName !in ROOT_READ_TOOLS) return null
        val raw = rawPath?.trim().orEmpty()
        if (raw.isEmpty() || raw == "." || raw == "./") return null
        val hasTraversal = hasParentTraversal(raw)

        // ① `~` 展开（R2-P0-01：必须在判定之前展开，不能直接放行）
        val expanded: String? = when {
            raw == "~" -> homeBase
            raw.startsWith("~/") || raw.startsWith("~") -> {
                if (homeBase.isNullOrBlank()) null else homeBase.trimEnd('/') + raw.removePrefix("~")
            }
            else -> raw
        }
        if (expanded.isNullOrBlank()) {
            // 有 `~` 但拿不到家目录：无法确认落点；含 `..` 就按敏感处理（宁可多问一次）
            return if (raw.startsWith("~") && hasTraversal) raw else null
        }

        val absolute: String = if (expanded.startsWith("/")) {
            expanded
        } else {
            val base = workspace?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
                ?: return if (hasTraversal) expanded else null
            "$base/$expanded"
        }

        // ② `/proc/*/root` 别名归一（root 下等价于 `/`）
        val stripped = stripRootAlias(absolute)
        val usedAlias = stripped != absolute

        // ③ 符号链接解析（canonical 失败时退回文本归一化）
        val canonical = canonicalize?.invoke(stripped)?.takeIf { it.isNotBlank() }
        val normalized = ShellTools.normalizeRootPath(canonical ?: stripped) ?: return null

        // ④ 归一化后落在 /data 下的其它 App/系统数据 → 必须审批
        if (ShellTools.isSensitiveRootPath(normalized, workspace)) return normalized

        // ⑤ 无法 canonical（解不开链接/无权限）且含 `..`/使用 root 别名：不能证明安全 → 审批
        if (canonical == null && (hasTraversal || usedAlias)) return normalized
        return null
    }

    /** 路径里是否含 `..` 段（纯逻辑，可单测）。 */
    fun hasParentTraversal(path: String): Boolean =
        path.replace('\\', '/').split('/').any { it == ".." }
}

/**
 * MCP 工具定义的稳定顺序（纯函数，可单测）：名字升序；同名的保持相对顺序（稳定排序）。
 *
 * 2026-11-07 P1.2：工具定义块是请求里大且每步不变的一整块，Anthropic 在最后一个工具上打
 * `cache_control`（整块缓存）。顺序抖动会让整块缓存每步作废，所以这里固定顺序。
 */
internal fun stableMcpDefs(defs: List<LlmToolDef>): List<LlmToolDef> = defs.sortedBy { it.name }


