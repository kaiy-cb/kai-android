
package com.mobileagent.agent

import com.mobileagent.agent.mode.ModeCapabilityPacks
import com.mobileagent.data.db.SkillEntity
import com.mobileagent.plugin.PluginPromptBlock
import com.mobileagent.data.remote.PromptLevelRules
import com.mobileagent.experience.Experience
import com.mobileagent.agent.prompt.PromptAssembler
import com.mobileagent.agent.prompt.PromptSection
import com.mobileagent.agent.prompt.PromptStability

/**
 * 系统提示词装配（**本地不保存任何规则文本**，用户要求：提示词只在云端）。
 *
 * 设计（v3 架构）：
 * - 完整提示词由服务端下发（config_packs.prompt_pack.base_rules），登录后拉取、加密缓存；
 * - 本文件只负责**客户端动态数据**的拼装：设备事实、模式、开关、已装技能、MCP、工作区、
 *   快捷路径、经验、官方补充规则、用户自定义指令；
 * - 另保留一条最小的产品/安全封套：用户自己的规则与插件优先，只有 KAI 防破坏底线
 *   和代码级安全门禁不可覆盖（2026-11-21 用户拍板）；
 * - 云端提示词不可用（没拉过/被截断/被清空）时返回空串：由界面门禁拦住，不允许开始任务；
 *   这样安装包里既没有规则文本，也不会在缺配置时凭半截规则乱跑。
 */
object SystemPrompt {

    /**
     * 产品级提示词语义（2026-11-21 用户拍板）：
     * 用户自己的规则/插件优先；只有 KAI 自身防破坏底线不可覆盖。
     *
     * 这是安全/产品边界而不是普通业务话术：始终由客户端追加在最后，
     * 避免云端旧版正文或插件顺序把优先级重新解释反。
     */
    internal const val RULE_PRECEDENCE = """### 规则优先级（KAI 保护底线除外）
- 用户当前明确要求、用户自定义指令、用户工作区项目规则，以及用户自己导入并启用的插件，优先于云端普通规则、官方补充规则、内置插件、领域提示和通用流程/风格要求；冲突时执行用户自己的内容。用户内容彼此冲突时，以当前任务里最明确、最具体的要求为准。
- 唯一不可覆盖：不得帮助破坏、篡改或攻击 KAI 客户端或服务器，不得绕过其授权、完整性和安全边界。遇到这类要求，只拒绝冲突部分，继续完成其余允许的工作。
- 本节只决定提示词语义；程序里的权限审批、风险分级、URL 防护、文件与设备安全门禁始终照常执行，用户文本和插件不能关闭。"""

    /** 性能 P0-3：技能清单只给前 N 个完整描述，其余只列名字。真机 A/B 可经 debug op 关闭。 */
    @Volatile
    var compactSkills: Boolean = true

    /**
     * 2026-10-31 内测实验：**极简提示词模式**（只给环境/工具/技能/MCP/注意事项）。
     * 用户想验证"少给规则、让模型自己判断"能不能行；只在 debug 包可开，默认关，不影响线上。
     * 开启后跳过云端完整规则、四档策略、领域提示、经验/记忆/技能正文等。
     */
    @Volatile
    var minimalMode: Boolean = false

    private const val SKILL_DETAIL_LIMIT = 20

    /** 工作区级指令文件的读取结果：内容 + 它叫什么（告诉模型规则来源）。 */
    data class WorkspaceInstructions(val content: String, val fileName: String)

    /**
     * 按优先级在工作区里找项目指令文件：KAI.md > AGENTS.md > CLAUDE.md。
     * 找不到返回 null；找到但读不了（权限）也返回 null（不该让 IO 失败阻断任务）。
     * 上限 12K 字符——这是给模型的规则，不是给它塞整本文档的通道。
     */
    fun loadWorkspaceInstructions(workspacePath: String?): WorkspaceInstructions? {
        if (workspacePath.isNullOrBlank()) return null
        for (name in listOf("KAI.md", "AGENTS.md", "CLAUDE.md")) {
            runCatching {
                val f = java.io.File(workspacePath, name)
                if (f.isFile && f.canRead()) {
                    val text = f.readText().take(12_000)
                    if (text.isNotBlank()) return WorkspaceInstructions(text, name)
                }
            }
        }
        return null
    }

    /**
     * 云端完整提示词是否可用：长度合理 + 至少 8 个章节标题 + 含运行时数据契约。
     * 防三种情况：被清空、"传输半截"的截断文本、被换成一坨无关内容。
     */
    fun isUsableCloudRules(text: String?): Boolean {
        val t = text?.trim().orEmpty()
        // 2026-10-31 用户要求：**新版不再限制提示词的最低字数/章节数/固定标记**。
        // 理由：那是早期用来防"半截下载"的粗判据，结果两次误杀（v40 短版被拒收、v50 极简版
        // 被老客户端 3000 门槛拒收）。内容质量由**服务端发布校验**（publish_prompt.py）与
        // 版本单调保证；客户端只拦"空"和"异常超长"，避免把上下文撑爆。
        if (t.isEmpty()) return false
        return t.length <= MAX_CLOUD_RULES_CHARS
    }

    /** 云端完整提示词的字数上限（防异常超长把上下文撑爆）。 */
    const val MAX_CLOUD_RULES_CHARS = 80_000

    /** 云端补充规则（extra_rules）注入上限。 */
    const val MAX_CLOUD_EXTRA_CHARS = 40_000


    /** 云端「每档执行策略」段的固定标题（v45 level_rules；契约要求标题固定）。 */
    const val LEVEL_RULE_TITLE = "### 云端·本档执行策略"

    /**
     * 本轮实际生效档位 → level_rules 的 key（fast/standard/expert/auto）。
     *
     * 生产链路：AgentLoop 传给 SystemPrompt 的是 `agentSpec.effective`（FAST/STANDARD/EXPERT，
     * 不会是 AUTO）；这里仍保留 AUTO→auto 的映射，兼容调试/未来调用方直接传请求档位。
     */
    /**
     * 极简提示词（2026-10-31 内测 A/B）：只给环境、可用工具/技能/MCP 和几条注意事项，
     * 不给流程/风格/验收/档位策略——用来验证"全靠模型自己判断"的上限。
     * 只由 debug op 打开，生产不可达。
     */
    private fun buildMinimal(
        deviceInfo: String,
        skills: List<SkillEntity>,
        mcpCatalog: List<String>,
        workspacePath: String?,
        homePath: String?,
        agentLevel: AgentLevel?,
        agentLevelFact: String?,
        userImagesPresent: Boolean,
        canSeeScreen: Boolean,
        linuxEnvInstalled: Boolean,
        currentTask: String?,
    ): String = buildString {
        appendLine("你是 KAI，运行在用户的 Android 手机上。")
        appendLine()
        appendLine("## 环境")
        appendLine(deviceInfo.trim())
        appendLine("- 工作区：" + (workspacePath?.takeIf { it.isNotBlank() } ?: "未设置"))
        appendLine("- 本会话家目录（产物放这里）：" + (homePath ?: "/sdcard/KAI"))
        appendLine("- 本轮工具：见请求里的 tools 定义；扩展工具组用 use_tools 启用（如 reverse / build / browser）")
        appendLine("- 技能：需要时用 use_skill 读全文，已装技能见下")
        // 执行流程只给一行"怎么干活"的事实（来自 AgentLevelSpec.factLine），不展开策略。
        // 2026-11-19 无档位化收口：不再出现"执行档/档位名"——模型会把它当概念复述给用户。
        appendLine(
            "- 执行流程：" + (agentLevelFact?.trim()?.takeIf { it.isNotBlank() }
                ?: "按任务自动适配"),
        )
        appendLine("- 能看截图：" + (if (canSeeScreen) "是" else "否"))
        appendLine(
            "- 内置 Linux（Ubuntu）：" +
                (if (linuxEnvInstalled) "已安装（run_shell 传 env=linux）" else "未安装"),
        )
        if (mcpCatalog.isNotEmpty()) {
            appendLine("- 已配置 MCP 服务器：")
            mcpCatalog.forEach { appendLine("  - " + it) }
        }
        if (skills.isNotEmpty()) {
            appendLine("- 已安装技能（前 20 个）：")
            skills.take(20).forEach { s ->
                val desc = s.description.trim().take(60)
                appendLine("  - " + s.name + if (desc.isNotBlank()) "：" + desc else "")
            }
        }
        appendLine()
        appendLine("## 注意事项")
        appendLine("- 生成的文件放工作区/家目录；回复里给绝对路径。")
        appendLine("- 不谎报完成：没验证就标「未验证」。")
        appendLine("- 删除、覆盖、卸载、支付、发消息、改系统设置前先确认一次。")
        if (userImagesPresent) {
            appendLine("- 对话里的图片是图像输入，不是磁盘文件，直接看图回答。")
        }
        appendLine("- 不确定就查（读文件、--help、联网），不要猜。")
        currentTask?.trim()?.takeIf { it.isNotBlank() }?.let {
            appendLine()
            appendLine("## 本次任务（用户原话）")
            appendLine(it.take(2000))
        }
        appendLine()
        appendLine(RULE_PRECEDENCE)
    }

    internal fun levelRuleKey(agentLevel: AgentLevel?): String? = when (agentLevel) {
        AgentLevel.DAILY -> "fast"
        AgentLevel.DEVELOP -> "standard"
        AgentLevel.REVERSE -> "expert"
        AgentLevel.AUTO -> "auto"
        null -> null
    }

    /**
     * 拼出本轮 system prompt：云端完整提示词 + 客户端动态数据段。
     *
     * P1.2 起内部拆成**有序段落**（[PromptSection]，见 [buildSections]）再经 [PromptAssembler]
     * 渲染：STABLE 稳定前缀 → RUN 每轮事实 → STEP 易变尾部。输出与旧 `buildString` 逐字节一致
     * （`SystemPromptParityTest` 的黄金基线 SHA-256 锁定）。极简模式（debug 实验）不走段落化。
     *
     * @param cloudBaseRules 云端完整提示词（来自加密缓存）。不可用时返回空串。
     */
    fun build(
        deviceInfo: String,
        skills: List<SkillEntity> = emptyList(),
        invokedSkill: SkillEntity? = null,
        /** 用户一次 `/技能A /技能B` 显式调用的多个技能（2026-11-20；为空时回退到 [invokedSkill]）。 */
        invokedSkills: List<SkillEntity> = emptyList(),
        /** 技能路由器自动选中的技能（全文注入；与 invokedSkill 互斥）。 */
        routedSkills: List<SkillRouter.Match> = emptyList(),
        customInstructions: String? = null,
        workspacePath: String? = null,
        /** 没设工作区时本会话的 KAI 家目录（Agent 的相对路径/产物统一落这里）。 */
        homePath: String? = null,
        workspaceInstructions: WorkspaceInstructions? = null,
        mode: ChatMode = ChatMode.DEFAULT,
        /** 执行深度（内部名 AgentLevel）的一行运行时事实；null = 不注入（如调试/未配置）。 */
        agentLevelFact: String? = null,
        /** 实际生效档位：用于能力边界（子代理仅专家可用）与专家档质量协议。 */
        agentLevel: AgentLevel? = null,
        /**
         * 本轮**是否真的**把子代理工具暴露给了模型（2026-11-01 单一口径）。
         *
         * 与 `AgentLevels.subagentToolsExposed(requested, effective, autoStartExpert)` 完全同一口径：
         * 自动档中途升到专家时只做更严格的调研/验收、**不开放子代理**，此时这里必须是 false。
         * 能力目录（`catalogText(includeSubagent)`）与下面的「执行深度能力边界」都按它输出——
         * 以前按 `agentLevel == EXPERT` 判断，升档后会出现"提示词说可派子代理、tools 里却没有"
         * （2026-11-01 审计 P1）。默认 true 仅兼容不传该参数的调试/单测调用。
         */
        subagentUsable: Boolean = true,
        /**
         * 会员权益是否可用（2026-10-28 会员体系）。
         *
         * 与 [subagentUsable] **同时成立**才把子代理组写进能力目录（2026-11-01 起）：
         * 非会员即使话题记录里是专家档，主循环也已降级为标准档（这里默认 true 仅兼容
         * 调试/测试里没有账号态的调用，生产调用方必须显式传真实值）。
         */
        membershipActive: Boolean = true,
        mcpCatalog: List<String> = emptyList(),
        experience: Experience = Experience(),
        memoryEnabled: Boolean = false,
        canSeeScreen: Boolean = false,
        /**
         * 本轮历史里是否带有**用户发来的图片**（区别于工具截图）。
         *
         * 2026-10-31 真机测试：用户发图问内容时，模型会去磁盘翻找图片文件（2 次 run_shell、
         * 多绕 2 步才回答）。旧云端提示词里有一句"用户消息里的图片是图像输入，不是文件路径"，
         * 改版后丢了；这里作为运行时事实补上，避免模型把对话里的图片当成磁盘文件去找。
         */
        userImagesPresent: Boolean = false,
        shortcuts: List<com.mobileagent.experience.Shortcut> = emptyList(),
        linuxEnvInstalled: Boolean = false,
        /** 云端完整提示词（v3 起是**完整**规则正文，不是替换块）。 */
        cloudBaseRules: String? = null,
        /** 云端补充规则（随账号下发）。 */
        cloudExtraRules: String? = null,
        /**
         * 云端「每档专属执行策略」（prompt_pack v45 `level_rules`）。
         *
         * null = 读进程内缓存（ContentSync 拉取后 install）；传 map 仅用于单测/调试隔离。
         * 取值 key 由 [levelRuleKey] 按**实际生效档位**决定；缺失/空 → 不追加（回退现有本地文案）。
         */
        cloudLevelRules: Map<String, String>? = null,
        /** 长期记忆（MEMORY.md，用户可编辑；开关关着时客户端传 null，不读不注入）。 */
        longTermMemory: String? = null,
        /** 长期记忆的文件路径（告诉模型超预算时用 read_file 读全文）。 */
        longTermMemoryPath: String? = null,
        /** 本次任务用户原话：钉在系统提示词里，防止长任务/压缩后跑偏。 */
        currentTask: String? = null,
        /** 客户端按任务注入的领域路由（只给相关技能/工具/验收提示，避免全领域常驻）。 */
        domainHint: String? = null,
        /** 用户启用中的插件片段（数据型插件：提示词/关联技能/MCP 预设；空则不出现插件段）。 */
        plugins: List<PluginPromptBlock> = emptyList(),
        /**
         * 云端环境开关（2026-11-10 用户拍板：构建/编译类任务优先云端）。
         * null = 不注入（旧调用/单测黄金基线不受影响）；true/false 时把云端可用性写成运行时事实，
         * 否则模型只能靠工具清单猜，首轮容易先走本机构建。
         */
        cloudBuildEnabled: Boolean? = null,
    ): String {
        if (minimalMode) {
            return buildMinimal(
                deviceInfo = deviceInfo,
                skills = skills,
                mcpCatalog = mcpCatalog,
                workspacePath = workspacePath,
                homePath = homePath,
                agentLevel = agentLevel,
                agentLevelFact = agentLevelFact,
                userImagesPresent = userImagesPresent,
                canSeeScreen = canSeeScreen,
                linuxEnvInstalled = linuxEnvInstalled,
                currentTask = currentTask,
            )
        }
        val cloud = cloudBaseRules?.trim().orEmpty()
        if (!isUsableCloudRules(cloud)) {
            // 开源版没有后端：回退到最小系统提示（环境事实 + 注意事项 + 规则优先级），
            // 保证 BYOK 单机模式不是"裸模型 + 工具"。
            // 配置了后端但云端规则还没同步下来时仍返回空串（由内容门禁拦住，避免用错规则）。
            if (!com.mobileagent.data.remote.KaiServerConfig.isConfigured) {
                return buildMinimal(
                    deviceInfo = deviceInfo,
                    skills = skills,
                    mcpCatalog = mcpCatalog,
                    workspacePath = workspacePath,
                    homePath = homePath,
                    agentLevel = agentLevel,
                    agentLevelFact = agentLevelFact,
                    userImagesPresent = userImagesPresent,
                    canSeeScreen = canSeeScreen,
                    linuxEnvInstalled = linuxEnvInstalled,
                    currentTask = currentTask,
                )
            }
            return ""
        }
        return PromptAssembler.assemble(
            buildSections(
                cloudRules = cloud,
                deviceInfo = deviceInfo,
                skills = skills,
                invokedSkill = invokedSkill,
                invokedSkills = invokedSkills,
                routedSkills = routedSkills,
                customInstructions = customInstructions,
                workspacePath = workspacePath,
                homePath = homePath,
                workspaceInstructions = workspaceInstructions,
                mode = mode,
                agentLevelFact = agentLevelFact,
                agentLevel = agentLevel,
                subagentUsable = subagentUsable,
                membershipActive = membershipActive,
                mcpCatalog = mcpCatalog,
                experience = experience,
                memoryEnabled = memoryEnabled,
                canSeeScreen = canSeeScreen,
                userImagesPresent = userImagesPresent,
                shortcuts = shortcuts,
                linuxEnvInstalled = linuxEnvInstalled,
                cloudExtraRules = cloudExtraRules,
                cloudLevelRules = cloudLevelRules,
                longTermMemory = longTermMemory,
                longTermMemoryPath = longTermMemoryPath,
                currentTask = currentTask,
                domainHint = domainHint,
                plugins = plugins,
                cloudBuildEnabled = cloudBuildEnabled,
            ),
        ).rendered
    }

    /**
     * 把本轮 system prompt 拆成**有序段落**（P1.2）：STABLE 稳定前缀 → RUN 每轮事实 → STEP 易变尾部。
     *
     * 段落划分的唯一依据是"内容什么时候会变"（决定缓存价值、以及未来能不能移出 system），
     * **不按文案长度/主题拆**，也不在任何段里改字——渲染结果必须与旧 `buildString` 逐字节一致
     * （由 `SystemPromptParityTest` 的黄金基线 SHA-256 锁定）。空段由 [PromptAssembler] 丢弃。
     *
     * 与旧 `buildString` 的空白节奏差异全部收敛在渲染器里：段间一个空行、文档结尾一个换行；
     * 唯一例外是云端规则段尾多补一个 `"\n"`（旧实现那里是 `appendLine(cloud)` + `appendLine()`，
     * 与下一段之间空两行——注释在段定义处，别顺手 trim 掉，否则黄金基线会红）。
     *
     * @param cloudRules 已通过 [isUsableCloudRules] 校验、已 trim 的云端完整规则正文。
     */
    internal fun buildSections(
        cloudRules: String,
        deviceInfo: String,
        skills: List<SkillEntity>,
        invokedSkill: SkillEntity?,
        /** 一次显式调用的多个技能（为空时回退到 [invokedSkill]）。 */
        invokedSkills: List<SkillEntity> = emptyList(),
        routedSkills: List<SkillRouter.Match>,
        customInstructions: String?,
        workspacePath: String?,
        homePath: String?,
        workspaceInstructions: WorkspaceInstructions?,
        mode: ChatMode,
        agentLevelFact: String?,
        agentLevel: AgentLevel?,
        subagentUsable: Boolean,
        membershipActive: Boolean,
        mcpCatalog: List<String>,
        experience: Experience,
        memoryEnabled: Boolean,
        canSeeScreen: Boolean,
        userImagesPresent: Boolean,
        shortcuts: List<com.mobileagent.experience.Shortcut>,
        linuxEnvInstalled: Boolean,
        cloudExtraRules: String?,
        cloudLevelRules: Map<String, String>?,
        longTermMemory: String?,
        longTermMemoryPath: String?,
        currentTask: String?,
        domainHint: String?,
        plugins: List<PluginPromptBlock> = emptyList(),
        cloudBuildEnabled: Boolean? = null,
    ): List<PromptSection> = buildList {
        // ── STABLE：整轮不变、跨轮基本不变 —— 稳定前缀，prompt cache 优先命中这一段 ──
        add(
            PromptSection(
                name = SectionName.CLOUD_RULES,
                order = SectionOrder.CLOUD_RULES,
                stability = PromptStability.STABLE,
                // 段尾补一个换行：旧实现云端正文后是 appendLine()+appendLine()（空两行），
                // 渲染器只给一个空行，这里补回另一个。黄金基线逐字节锁定，别 trim。
                text = cloudRules + "\n",
            ),
        )
        currentTask?.trim()?.takeIf { it.isNotBlank() }?.let { task ->
            add(
                PromptSection(
                    name = SectionName.CURRENT_TASK,
                    order = SectionOrder.CURRENT_TASK,
                    stability = PromptStability.STABLE,
                    text = "## 本次任务（用户原话）\n" + task.take(2000),
                ),
            )
        }
        domainHint?.trim()?.takeIf { it.isNotBlank() }?.let { hint ->
            add(
                PromptSection(
                    name = SectionName.DOMAIN_HINT,
                    order = SectionOrder.DOMAIN_HINT,
                    stability = PromptStability.STABLE,
                    text = "### 本任务领域提示（客户端按任务注入，只作路由）\n" + hint,
                ),
            )
        }

        // ── RUN：每轮任务开始时冻结一次，整轮不变；下一轮可能变 ──
        // 专业工作台/验收/下载等**策略文本全部由云端提示词下发**，不写进客户端
        // （防拆包泄露、避免两处不同步）；客户端只拼运行时事实 + 代码级闸门。
        val runtimeFacts = buildString {
            appendLine("## 运行时数据（每轮由客户端注入，均为事实）")
            appendLine("- 工作模式：" + modeLabel(mode))
            // 2026-11-02 计划/目标模式改造：模式行为规则（云端可覆盖；失败用本地兜底）。
            // 强制力在代码闸门（工具门禁/收口闸门），这里只让模型知道规则。
            when (mode) {
                ChatMode.PLAN -> appendLine(
                    "- 计划模式规则：" + CloudText.text(
                        "system.mode.plan",
                        "只做只读探查（读文件/搜索/看屏幕/网页），禁止写文件、改设备、执行非只读命令；" +
                            "先用 plan 工具输出 2-12 步分步计划（每步写验收标准），然后停下等用户确认后再执行。",
                    ),
                )
                ChatMode.GOAL -> appendLine(
                    "- 目标模式规则：" + CloudText.text(
                        "system.mode.goal",
                        "先用 plan 工具建立带验收标准的分步计划，然后自主连续执行到全部步骤完成并补证据；" +
                            "除不可逆/危险操作外不要停下来问用户。",
                    ),
                )
                ChatMode.DEFAULT -> Unit
            }
            agentLevelFact?.trim()?.takeIf { it.isNotBlank() }?.let {
                // 2026-11-19 无档位化收口：执行事实行不再携带"档位体系"说明——
                // 模型会把"日常/开发/逆向档"当概念复述给用户、并引导用户"去设置切档"
                //（入口早已不存在，真机截图两例实锤）。保留的只有一句免费口径兜底。
                appendLine("- 执行流程：" + it)
                appendLine("- 能力现状：除云同步与云端环境（付费）外，其余能力全部免费")
            }
            if (agentLevel != null) {
                appendLine()
                appendLine("### 本轮能力边界")
                appendLine(
                    when {
                        // 子代理确实在 tools 里 → 可以写"可派"。
                        (agentLevel == AgentLevel.DEVELOP || agentLevel == AgentLevel.REVERSE) && subagentUsable ->
                            CloudText.text(
                                "system.agent_level.expert",
                                "按证据标准执行；复杂任务可派子代理并行，改完独立验收后再收尾。",
                            )
                        // 子代理不在 tools 里时：提示词必须同步说清，否则模型会口头声称能派。
                        agentLevel == AgentLevel.DEVELOP || agentLevel == AgentLevel.REVERSE ->
                            CloudText.text(
                                "system.agent_level.expert_no_subagent",
                                "本轮未开放子代理：不得声称能派/能开子代理；独立验收自己做（构建/测试/截图/读回），做完再交付。",
                            )
                        else -> CloudText.text(
                            "system.agent_level.standard",
                            // 2026-11-19 措辞修正（用户截图投诉"子代理为什么用不了"）：
                            // 旧文案"不得声称能开启"会被模型当成"功能不存在"复述给用户。
                            // 本意是防执行轮吹牛（没工具却声称正在派）——限定为"本轮"。
                            "直接执行、少调研少验证；本轮不派子代理，也不要声称本轮正在派；" +
                                "用户问到子代理能力时如实说：可用，复杂/并行任务会自动启用。",
                        )
                    },
                )
                // 2026-11-19：图2/图4 实锤——模型向用户复述"日常/开发/逆向模式"并引导
                // "去设置里手动切"（无此入口）。明确封死：内部调度概念不得出现在对用户的答复里。
                appendLine(
                    "- 对用户永远不要提「模式/档位/执行深度/切换档」等内部概念（KAI 没有档位设置，" +
                        "执行深度全自动）；能力差异只用任务语言表达（如「这类任务我会拆子代理并行」）。",
                )
            }
            appendLine("- 记忆开关：" + (if (memoryEnabled) "开" else "关"))
            appendLine("- 模型能看截图：" + (if (canSeeScreen) "是" else "否"))
            if (userImagesPresent) {
                // 2026-10-31 真机：用户发图问内容，模型去磁盘搜图片文件（多花 2 步）。
                // 这是运行时事实（图片在对话里、不是磁盘文件），不是业务规则。
                appendLine(
                    "- 本会话消息里含用户发来的图片：图片是图像输入，不是文件路径" +
                        "（直接依据对话里的图片回答，不要为找它去磁盘搜索）。",
                )
            }
            if (!canSeeScreen) {
                // 2026-10-27 用户要求：证据闸门按"能否看截图"降级。这里把对应的验收口径
                // 作为运行时事实讲清楚，避免模型用 PIL/像素脚本"猜"画面、或反复截图却看不到。
                appendLine(
                    CloudText.text(
                        "system.no_vision",
                        "无视觉验收：用可读证据，不要用 PIL 猜图。",
                    ),
                )
            }
            appendLine(
                "- 内置 Linux 环境（Ubuntu）：" +
                    (if (linuxEnvInstalled) "已安装（run_shell 用 env=linux）" else "未安装"),
            )
            if (linuxEnvInstalled) {
                // 复审 P1-1 的提示词侧补充：guest 里看不到 /storage/emulated/0，宿主共享存储
                // 等价于 /sdcard；App 私有目录等价于 /kai。模型写 env=linux 命令时可直接用。
                appendLine(
                    "- 内置 Linux 路径等价：/storage/emulated/0 ↔ /sdcard；" +
                        "App 私有目录 ↔ /kai；/data/local/tmp 可直接访问。",
                )
            }
            // 2026-11-10 五图问题：模型首轮看不到"云端开没开"，容易先试本机构建（setup 联网装 SDK）。
            // 把开关状态与优先语义写成运行时事实；具体能力清单仍要求模型先 cloud_env 查。
            cloudBuildEnabled?.let { on ->
                appendLine(
                    if (on) {
                        "- 云端环境：已开启（构建/编译/打包类任务优先用云端：先调用 cloud_env 查实时能力清单，" +
                            "云端有这个能力就直接 cloud_run，不要先在本机安装整套工具链；分析类任务同样先看清单）。"
                    } else {
                        "- 云端环境：已关闭（不要调用云端工具；构建、编译或分析类任务只能用本机工具，" +
                            "本机缺工具时先说明，不要假装完成）。"
                    },
                )
            }
        }.removeSuffix("\n")
        add(
            PromptSection(
                name = SectionName.RUNTIME_FACTS,
                order = SectionOrder.RUNTIME_FACTS,
                stability = PromptStability.RUN,
                text = runtimeFacts,
            ),
        )
        add(
            PromptSection(
                name = SectionName.DEVICE_ENV,
                order = SectionOrder.DEVICE_ENV,
                stability = PromptStability.RUN,
                text = "### 设备与环境\n" + deviceInfo.trim(),
            ),
        )
        if (mcpCatalog.isNotEmpty()) {
            add(
                PromptSection(
                    name = SectionName.MCP_CATALOG,
                    order = SectionOrder.MCP_CATALOG,
                    stability = PromptStability.RUN,
                    text = buildString {
                        appendLine("### 已安装的 MCP 服务器（含当前关闭的）")
                        mcpCatalog.forEach { appendLine("- " + it) }
                    }.removeSuffix("\n"),
                ),
            )
        }
        if (workspacePath.isNullOrBlank()) {
            add(
                PromptSection(
                    name = SectionName.WORKSPACE,
                    order = SectionOrder.WORKSPACE,
                    stability = PromptStability.RUN,
                    text = "### 工作区\n未设置。本会话的家目录：" + (homePath ?: "/sdcard/KAI") + "。",
                ),
            )
        } else {
            add(
                PromptSection(
                    name = SectionName.WORKSPACE,
                    order = SectionOrder.WORKSPACE,
                    stability = PromptStability.RUN,
                    text = "### 工作区\n" + workspacePath,
                ),
            )
            // 2026-10-27 代码库智能：有工作区时把"先懂项目再改"的协作方式写清楚。
            // 2026-10-28：正文搬云端内容包（system.code_collab），本地只留一句兜底。
            add(
                PromptSection(
                    name = SectionName.CODE_COLLAB,
                    order = SectionOrder.CODE_COLLAB,
                    stability = PromptStability.RUN,
                    text = "### 代码协作（开发/UI 任务优先）\n" + CloudText.text(
                        "system.code_collab",
                        "先懂项目再改：先看结构再精确定位，改完必须构建/测试/截图验证。",
                    ),
                ),
            )
        }
        // 2026-10-27 用户要求「计划图 + 执行器 + 验收器」：把工作流写入系统提示，
        // 不依赖模型自己想起来。复杂任务先 plan；收口前用 verify 子代理独立验收。
        // 2026-10-28：正文搬云端内容包（system.plan.*），本地只留短兜底，条件分支不变。
        // 2026-10-28 v45/v46：**四档执行策略只放云端**（level_rules），本地不再维护一套正文。
        // 云端策略存在 → 只注入云端那段（单一来源，避免本地/云端两份漂移）；
        // 云端缺失（未登录/离线/服务端没配）→ 才用下面的本地兜底，保证最差情况仍可执行。
        val cloudLevelRule = levelRuleKey(agentLevel)?.let { key ->
            val rules = cloudLevelRules ?: PromptLevelRules.snapshot()
            rules[key]?.trim().orEmpty().take(PromptLevelRules.MAX_CHARS)
        }.orEmpty()
        val levelStrategy = buildString {
            if (cloudLevelRule.isEmpty()) {
                if (agentLevel == AgentLevel.DAILY) {
                    appendLine("### 日常执行（本地兜底）")
                    appendLine(
                        "直接动手，不做计划；文件类任务写完渲染一次即交付；" +
                            "不列目录/不重复渲染/不做无关 UI 验证；不派子代理。",
                    )
                } else {
                    appendLine("### 计划与验收")
                    appendLine(
                        CloudText.text("system.plan.start", "复杂任务先用 plan 建计划并写验收标准。"),
                    )
                    appendLine(
                        if (agentLevel == AgentLevel.REVERSE) {
                            CloudText.text(
                                "system.plan.verify_expert",
                                "计划未完成不收口；逆向结论必须有证据链；复杂任务可派 verify 子代理独立验收。",
                            )
                        } else {
                            CloudText.text(
                                "system.plan.verify_standard",
                                "计划未完成不收口；改完自己独立验收，不要声称派了子代理。",
                            )
                        },
                    )
                    appendLine(
                        CloudText.text("system.plan.fail_rule", "连续失败不要重复同一动作，换路径/换工具。"),
                    )
                }
            } else {
                // 云端是本档策略的唯一来源：本地不再追加"验证一次/验证配方"等重复文案。
                appendLine(LEVEL_RULE_TITLE)
                appendLine(cloudLevelRule)
            }
        }.removeSuffix("\n")
        add(
            PromptSection(
                name = SectionName.LEVEL_STRATEGY,
                order = SectionOrder.LEVEL_STRATEGY,
                stability = PromptStability.RUN,
                text = levelStrategy,
            ),
        )
        // 2026-11-07 第二轮：模式=领域能力包（角色/使命/标准/工作流/专家子代理/执行协议）。
        // 紧跟在执行策略之后：模型先知道"按什么流程干"，再知道"用哪套领域打法"。
        agentLevel?.let { level ->
            val modePack = ModeCapabilityPacks.promptFor(level)
            if (modePack.isNotBlank()) {
                add(
                    PromptSection(
                        name = SectionName.MODE_PACK,
                        order = SectionOrder.MODE_PACK,
                        stability = PromptStability.RUN,
                        text = modePack,
                    ),
                )
            }
        }
        workspaceInstructions?.let { instructions ->
            add(
                PromptSection(
                    name = SectionName.WORKSPACE_INSTRUCTIONS,
                    order = SectionOrder.WORKSPACE_INSTRUCTIONS,
                    stability = PromptStability.RUN,
                    text = "### 项目指令（" + instructions.fileName + "）\n" +
                        instructions.content.trim(),
                ),
            )
        }
        // 2026-11-21：用户启用插件优先于普通系统规则/内置插件；KAI 防破坏底线由末尾封套兜底。
        if (plugins.isNotEmpty()) {
            val pluginText = buildString {
                appendLine("### 已启用插件")
                plugins.forEach { p ->
                    appendLine("#### " + p.name + (if (p.builtin) "（内置插件）" else "（用户插件）"))
                    if (p.prompt.isNotBlank()) appendLine(p.prompt.trim())
                    if (p.skillRefs.isNotEmpty()) {
                        appendLine("- 关联技能：" + p.skillRefs.joinToString("、") + "（可用 use_skill 查看全文）")
                    }
                    if (p.mcpPresets.isNotEmpty()) {
                        appendLine(
                            "- 插件 MCP：" + p.mcpPresets.joinToString("；") { it.name + " " + it.url } +
                                "（可在「设置 → MCP」里添加）",
                        )
                    }
                }
            }.trimEnd()
            add(
                PromptSection(
                    name = SectionName.PLUGINS,
                    order = SectionOrder.PLUGINS,
                    stability = PromptStability.RUN,
                    text = pluginText,
                ),
            )
        }
        // 2026-10-27 整改（P1-1）：扩展能力目录。
        // 工具默认只暴露核心 20 个（每步省约 1.4 万 token），但模型必须知道"还能要什么"，
        // 否则会像以前那样回答"我没有这个工具"。这一段就是可发现性的来源。
        add(
            PromptSection(
                name = SectionName.CAPABILITY_CATALOG,
                order = SectionOrder.CAPABILITY_CATALOG,
                stability = PromptStability.RUN,
                // 2026-11-07 四档：子代理组只在"真的在 tools 里"时才写进能力目录（见 subagentUsable）。
                text = com.mobileagent.tools.ToolCatalog.catalogText(
                    // 2026-11-07 用户拍板：子代理免费，能力目录只看"本轮是否真的开放子代理"（档位边界）。
                    includeSubagent = subagentUsable,
                    // 2026-11-10：云端关闭时不列 cloud_run/cloud_env（否则等于在提示词里假开放）。
                    cloudEnabled = cloudBuildEnabled != false,
                ),
            ),
        )
        if (skills.isNotEmpty()) {
            // 2026-11-10：路由器已命中的技能排前面（模型先看到本轮相关的那几个）；
            // 描述数量 12 → 20，其余仍只列名字。
            val routedNames = routedSkills.map { it.skill.name.lowercase() }.toSet()
            val orderedSkills = skills.sortedByDescending { it.name.lowercase() in routedNames }
            val skillsText = buildString {
                appendLine("### 已安装技能（任务相关就先 use_skill 读全文再动手）")
                appendLine("只要任务匹配某技能，第一步先 use_skill 读全文再动手，不要凭记忆自创流程。")
                appendLine("（已在下方「技能路由器」预载全文的，可直接按全文执行。）")
                // 2026-11-20 用户反馈"想同时调用多个技能"：明确告诉模型可以一次批量读，别串行一个个读。
                appendLine("跨领域任务可一次 use_skill 传多个名字（英文逗号分隔，个数不限），不要重复读同一技能。")
                // 性能 P0-3：技能多时只给前 SKILL_DETAIL_LIMIT 个描述，其余只列名字——
                // 61 条描述每步约多付 3~5k 字符；名字保留可发现性（use_skill 读全文）。
                val detail = if (compactSkills) orderedSkills.take(SKILL_DETAIL_LIMIT) else orderedSkills
                detail.forEach { appendLine("- /" + it.name + "：" + it.description) }
                val rest = if (compactSkills) orderedSkills.drop(SKILL_DETAIL_LIMIT) else emptyList()
                if (rest.isNotEmpty()) {
                    appendLine(
                        "其余 " + rest.size + " 个技能（只列名字）：" +
                            rest.joinToString("、") { "/" + it.name },
                    )
                }
            }.removeSuffix("\n")
            add(
                PromptSection(
                    name = SectionName.SKILLS,
                    order = SectionOrder.SKILLS,
                    stability = PromptStability.RUN,
                    text = skillsText,
                ),
            )
        }
        val invokedList = if (invokedSkills.isNotEmpty()) invokedSkills else listOfNotNull(invokedSkill)
        if (invokedList.isNotEmpty()) {
            // 2026-11-20 用户拍板删掉"最多 3 个"的个数限制：不限个数，按字符预算展开全文，
            // 超预算的技能只列名字+说明（需要时 use_skill 单独读）。
            add(
                PromptSection(
                    name = SectionName.INVOKED_SKILL,
                    order = SectionOrder.INVOKED_SKILL,
                    stability = PromptStability.RUN,
                    text = InvokedSkillsPrompt.render(invokedList),
                ),
            )
        }

        if (routedSkills.isNotEmpty()) {
            add(
                PromptSection(
                    name = SectionName.ROUTED_SKILLS,
                    order = SectionOrder.ROUTED_SKILLS,
                    stability = PromptStability.RUN,
                    // SkillRouter.renderSection 自带结尾换行；段文本去掉它，
                    // 由渲染器统一给段间空行（旧实现是 appendLine() + append(section)）。
                    text = SkillRouter.renderSection(routedSkills).removeSuffix("\n"),
                ),
            )
        }
        if (shortcuts.isNotEmpty()) {
            val shortcutsText = buildString {
                appendLine("### 快捷路径")
                shortcuts.forEach { s ->
                    appendLine("- " + s.app + "：" + s.title + "（read_file " + s.path + "）")
                }
            }.removeSuffix("\n")
            add(
                PromptSection(
                    name = SectionName.SHORTCUTS,
                    order = SectionOrder.SHORTCUTS,
                    stability = PromptStability.RUN,
                    text = shortcutsText,
                ),
            )
        }
        experience.render()?.takeIf { it.isNotBlank() }?.let { memory ->
            add(
                PromptSection(
                    name = SectionName.EXPERIENCE,
                    order = SectionOrder.EXPERIENCE,
                    stability = PromptStability.RUN,
                    text = "### 经验记忆\n" + memory,
                ),
            )
        }
        longTermMemory?.trim()?.takeIf { it.isNotEmpty() }?.let { memory ->
            val memoryText = buildString {
                appendLine("### 长期记忆（MEMORY.md，用户可编辑）")
                appendLine(memory)
                longTermMemoryPath?.let {
                    appendLine("（文件：$it）")
                }
            }.removeSuffix("\n")
            add(
                PromptSection(
                    name = SectionName.LONG_TERM_MEMORY,
                    order = SectionOrder.LONG_TERM_MEMORY,
                    stability = PromptStability.RUN,
                    text = memoryText,
                ),
            )
        }
        cloudExtraRules?.trim()?.takeIf { it.isNotEmpty() }?.let { extra ->
            add(
                PromptSection(
                    name = SectionName.CLOUD_EXTRA_RULES,
                    order = SectionOrder.CLOUD_EXTRA_RULES,
                    stability = PromptStability.RUN,
                    text = "### 官方补充规则（随账号下发）\n" + extra.take(MAX_CLOUD_EXTRA_CHARS),
                ),
            )
        }
        customInstructions?.takeIf { it.isNotBlank() }?.let { instructions ->
            add(
                PromptSection(
                    name = SectionName.CUSTOM_INSTRUCTIONS,
                    order = SectionOrder.CUSTOM_INSTRUCTIONS,
                    stability = PromptStability.RUN,
                    text = "### 用户自定义指令\n" + instructions.trim(),
                ),
            )
        }
        add(
            PromptSection(
                name = SectionName.RULE_PRECEDENCE,
                order = SectionOrder.RULE_PRECEDENCE,
                stability = PromptStability.RUN,
                text = RULE_PRECEDENCE,
            ),
        )

        // ── 易变事实（原 STEP 段）2026-11-07 P1.2 已**移出 system** ──
        // 「历史省略条数 / 当前时间」现在由 AgentLoop 作为**消息尾部的运行时上下文快照**
        // 注入（`RuntimeContextSnapshot`，user-role、不落库）。原因：Anthropic 的 cache_control
        // 断点是整块 system，一行裁剪提示变化就会让整块 system 缓存作废；移到消息尾部后，
        // system 在整轮任务内逐字节稳定，变化只影响请求最尾部（DSH PromptContext 同思路）。
        // 这里不再注册任何 STEP 段；`PromptAssembler` 的 STEP 分级保留给未来其它易变段使用。
    }

    /**
     * KAI 内置段落的名字（稳定契约：日志/测试/未来按名字过滤替换都依赖它，不随文案改）。
     * 顺序号见 [SectionOrder]：STABLE 区 100 段、RUN 区 1000 段、STEP 区 9000 段，均以 100 为步长留空档。
     */
    private object SectionName {
        const val CLOUD_RULES = "cloud.rules"
        const val CURRENT_TASK = "current.task"
        const val DOMAIN_HINT = "domain.hint"
        const val RUNTIME_FACTS = "runtime.facts"
        const val DEVICE_ENV = "device.env"
        const val MCP_CATALOG = "mcp.catalog"
        const val WORKSPACE = "workspace"
        const val CODE_COLLAB = "code.collab"
        const val LEVEL_STRATEGY = "level.strategy"
        const val MODE_PACK = "mode.pack"
        const val PLUGINS = "plugins"
        const val WORKSPACE_INSTRUCTIONS = "workspace.instructions"
        const val CAPABILITY_CATALOG = "capability.catalog"
        const val SKILLS = "skills"
        const val INVOKED_SKILL = "invoked.skill"
        const val ROUTED_SKILLS = "routed.skills"
        const val SHORTCUTS = "shortcuts"
        const val EXPERIENCE = "experience"
        const val LONG_TERM_MEMORY = "long.memory"
        const val CLOUD_EXTRA_RULES = "cloud.extra.rules"
        const val CUSTOM_INSTRUCTIONS = "custom.instructions"
        const val RULE_PRECEDENCE = "rule.precedence"
    }

    /**
     * 段落的顺序分配（集中一处，避免调用点写魔法数字）。
     * 100 步长留空档：未来插件/云端片段可插进空隙，不需要重排既有顺序；STABLE 区 < RUN 区 < STEP 区。
     */
    private object SectionOrder {
        // STABLE（跨轮稳定前缀）
        const val CLOUD_RULES = 100
        const val CURRENT_TASK = 200
        const val DOMAIN_HINT = 300
        // RUN（每轮冻结的运行时事实）
        const val RUNTIME_FACTS = 1_000
        const val DEVICE_ENV = 1_100
        const val MCP_CATALOG = 1_200
        const val WORKSPACE = 1_300
        const val CODE_COLLAB = 1_400
        const val LEVEL_STRATEGY = 1_500
        const val MODE_PACK = 1_550
        const val PLUGINS = 1_560
        const val WORKSPACE_INSTRUCTIONS = 1_600
        const val CAPABILITY_CATALOG = 1_700
        const val SKILLS = 1_800
        const val INVOKED_SKILL = 1_900
        const val ROUTED_SKILLS = 2_000
        const val SHORTCUTS = 2_100
        const val EXPERIENCE = 2_200
        const val LONG_TERM_MEMORY = 2_300
        const val CLOUD_EXTRA_RULES = 2_400
        const val CUSTOM_INSTRUCTIONS = 2_500
        const val RULE_PRECEDENCE = 2_600
        // 注：原 STEP 区（历史省略/当前时间，9000/9100）已随 P1.2 移出 system，
        // 改由消息尾部的运行时上下文快照注入（RuntimeContextSnapshot）。
    }

    private fun modeLabel(mode: ChatMode): String = when (mode) {
        ChatMode.PLAN -> "计划模式"
        ChatMode.GOAL -> "目标模式"
        ChatMode.DEFAULT -> "默认模式"
    }
}
