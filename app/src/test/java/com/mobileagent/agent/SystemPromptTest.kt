
package com.mobileagent.agent

import com.mobileagent.data.db.SkillEntity
import com.mobileagent.data.remote.PromptLevelRules
import com.mobileagent.data.repo.AgentPack
import com.mobileagent.data.repo.CloudPackStore
import com.mobileagent.experience.Shortcut
import com.mobileagent.plugin.PluginPromptBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 系统提示词装配契约。
 *
 * 商业版：安装包不带完整规则文本，云端规则缺失时返回空串（由内容门禁拦住）。
 * 开源版：没有配置后端时回退到**最小系统提示**（环境事实 + 注意事项），保证 BYOK 单机可用；
 * 完整商业规则正文仍只从云端下发。
 *
 * 这里锁三件事：
 * 1) 未配置后端时 → 非空的最小提示（且不含完整规则正文）；
 * 2) 有云端提示词时 → 原样保留 + 只追加「运行时数据」，不偷偷注入本地规则；
 * 3) 云端提示被截断/换成散文时 → 仍按"不可用"处理（配置了后端时返回空串）。
 */
class SystemPromptTest {

    /** 构造一份通过契约校验的假云端提示词（长度、章节数、运行时数据标记都达标）。 */
    private fun fakeCloud(): String = buildString {
        appendLine("# 云端完整提示词")
        for (i in 1..9) {
            appendLine("## 第 " + i + " 节")
            appendLine("x".repeat(360))
        }
        appendLine("## 运行时数据契约")
        appendLine("客户端会在末尾注入运行时数据。")
    }

    private fun build(
        cloud: String? = fakeCloud(),
        device: String = "设备：Android 15（OnePlus）",
        skills: List<SkillEntity> = emptyList(),
        invoked: SkillEntity? = null,
        routedSkills: List<SkillRouter.Match> = emptyList(),
        shortcuts: List<Shortcut> = emptyList(),
        workspace: String? = null,
        workspaceFile: SystemPrompt.WorkspaceInstructions? = null,
        plugins: List<PluginPromptBlock> = emptyList(),
        custom: String? = null,
        extra: String? = null,
        mode: ChatMode = ChatMode.DEFAULT,
        mcp: List<String> = emptyList(),
        memory: Boolean = false,
        vision: Boolean = false,
        userImages: Boolean = false,
        linux: Boolean = false,
        cloudEnabled: Boolean? = null,
        task: String? = null,
        agentLevelFact: String? = null,
        agentLevel: AgentLevel? = null,
        /** 2026-11-01：子代理工具是否真的在 tools 里（默认 true 保持旧用例语义）。 */
        subagentUsable: Boolean = true,
        levelRules: Map<String, String>? = null,
    ): String = SystemPrompt.build(
        deviceInfo = device,
        skills = skills,
        invokedSkill = invoked,
        routedSkills = routedSkills,
        customInstructions = custom,
        workspacePath = workspace,
        workspaceInstructions = workspaceFile,
        plugins = plugins,
        mode = mode,
        mcpCatalog = mcp,
        memoryEnabled = memory,
        canSeeScreen = vision,
        userImagesPresent = userImages,
        shortcuts = shortcuts,
        linuxEnvInstalled = linux,
        cloudBuildEnabled = cloudEnabled,
        cloudBaseRules = cloud,
        cloudExtraRules = extra,
        cloudLevelRules = levelRules,
        currentTask = task,
        agentLevelFact = agentLevelFact,
        agentLevel = agentLevel,
        subagentUsable = subagentUsable,
    )

    @Test
    fun `minimal mode only gives environment tools skills mcp and notes`() {
        SystemPrompt.minimalMode = true
        try {
            val out = build(
                cloud = fakeCloud(),
                device = "设备：Android 15（测试机）",
                skills = listOf(
                    SkillEntity(
                        id = 1,
                        name = "reverse-apk",
                        description = "APK 逆向流程",
                        content = "规则正文",
                        createdAt = 0L,
                    ),
                ),
                mcp = listOf("context7（2 个工具）"),
                linux = true,
                task = "快速分诊 cn.jthj.turbobunny",
            )
            assertTrue(out, out.contains("## 环境"))
            assertTrue(out, out.contains("家目录"))
            assertTrue(out, out.contains("reverse-apk"))
            assertTrue(out, out.contains("context7"))
            assertTrue(out, out.contains("## 注意事项"))
            assertTrue(out, out.contains("## 本次任务"))
            // 极简模式不再注入云端完整规则/档位策略，长度显著更短。
            assertFalse(out, out.contains("第 1 节"))
            assertTrue("极简提示词应显著更短：" + out.length, out.length < 2000)
        } finally {
            SystemPrompt.minimalMode = false
        }
    }

    @Test
    fun cloudPromptIsRequiredWhenServerConfigured() {
        // 开源默认构建未配置后端 → 最小提示兜底（见 SystemPromptOfflineFallbackTest）。
        // 这里验证兜底内容：非空、含身份与环境事实、不夹带完整规则正文。
        val offlineNull = build(cloud = null)
        val offlineEmpty = build(cloud = "")
        assertTrue("开源单机模式必须有最小提示", offlineNull.isNotEmpty())
        assertTrue("空串同样走最小提示", offlineEmpty.isNotEmpty())
        assertTrue("最小提示应说明身份", offlineNull.contains("KAI"))
        assertFalse("最小提示不应包含完整云端规则", offlineNull.contains("## 第 1 节"))
    }

    @Test
    fun acceptsShortStructureFreePromptButRejectsOversized() {
        // 2026-10-31 用户要求：新版不再限制最低字数/章节数/固定标记（旧客户端还有 3000 门槛，
        // 那是服务端发布时兼容，不是新版客户端的事）。短提示词只要非空就接受。
        val short = "你是 KAI，运行在手机上。工具见 tools 定义。"
        assertTrue("短提示词应可接受", SystemPrompt.isUsableCloudRules(short))
        assertTrue("没有「运行时数据」标记也接受", SystemPrompt.isUsableCloudRules("# 标题\n只有一段话"))
        assertFalse("空串仍拒绝", SystemPrompt.isUsableCloudRules("   "))
        assertFalse(
            "异常超长仍拒绝（防止撑爆上下文）",
            SystemPrompt.isUsableCloudRules("x".repeat(SystemPrompt.MAX_CLOUD_RULES_CHARS + 1)),
        )
        assertTrue("合格样例应通过", SystemPrompt.isUsableCloudRules(fakeCloud()))
    }

    @Test
    fun keepsCloudPromptVerbatimAndAppendsRuntimeData() {
        val prompt = build()
        assertTrue("云端正文原样保留", prompt.contains("# 云端完整提示词"))
        assertTrue("末尾有运行时数据段", prompt.contains("## 运行时数据"))
        assertTrue("运行时数据在云端正文之后", prompt.indexOf("## 运行时数据") > prompt.indexOf("# 云端完整提示词"))
    }

    @Test
    fun userImagesAreStatedAsImagesNotPaths() {
        assertFalse(
            "没有用户图片时不应注入这条事实",
            build().contains("图片是图像输入，不是文件路径"),
        )
        val prompt = build(userImages = true)
        assertTrue(
            "有用户图片时把「图片在对话里、不是磁盘文件」讲清楚",
            prompt.contains("本会话消息里含用户发来的图片：图片是图像输入，不是文件路径"),
        )
        assertTrue("并明确不要为找图去磁盘搜索", prompt.contains("不要为找它去磁盘搜索"))
    }

    @Test
    fun injectsDeviceModeAndSwitches() {
        val prompt = build(
            device = "设备：Android 15（OnePlus TestDevice）",
            mode = ChatMode.PLAN,
            memory = true,
            vision = true,
            linux = true,
                    )
        assertTrue(prompt.contains("设备：Android 15（OnePlus TestDevice）"))
        assertTrue(prompt.contains("工作模式：计划模式"))
        assertTrue(prompt.contains("记忆开关：开"))
        assertTrue(prompt.contains("模型能看截图：是"))
        assertTrue(prompt.contains("已安装（run_shell 用 env=linux）"))
        // P1.2：历史省略/当前时间已移出 system（改为消息尾部运行时快照），system 里不应再出现。
        assertFalse(prompt.contains("对话记录已被省略"))
    }

    @Test
    fun injectsAgentLevelFact() {
        val prompt = build(agentLevelFact = "专家（复杂任务先拆步；改动后必须验证）")
        assertTrue("执行流程要作为运行时事实注入", prompt.contains("- 执行流程：专家"))
        assertFalse("没传时不要凭空出现", build().contains("执行流程"))
    }

    @Test
    fun agentLevelFactIsNotDoublePrefixed() {
        // 回归：AgentLevel 的生产事实行曾经自带"执行模式："前缀，SystemPrompt 又拼一次，
        // 真机提示词里出现"执行模式：执行模式：快速"。这里锁死只有一层前缀。
        val spec = AgentLevels.resolve(AgentLevel.DEVELOP, "随便聊聊")
        val prompt = build(agentLevelFact = spec.factLine)
        assertTrue(prompt.contains("- 执行流程：开发任务"))
        assertFalse("不能出现双前缀", prompt.contains("执行流程：执行流程"))
    }

    @Test
    fun noVisionAddsReadableEvidenceRule() {
        // 用户 2026-10-27 要求：证据闸门按"能否看截图"降级。
        // 客户端事实里必须明确"不要像素猜图、用可读证据"，否则模型会为了验收去跑 PIL 脚本。
        val blind = build(vision = false)
        assertTrue(blind.contains("无视觉验收"))
        assertTrue(blind.contains("禁止用 PIL", ignoreCase = true) || blind.contains("不要用 PIL"))
        assertTrue("有视觉时不要塞无视觉规则", !build(vision = true).contains("无视觉验收"))
    }

    @Test
    fun injectsSkillsMcpAndWorkspace() {
        val skill = SkillEntity(
            id = 1, name = "android-reverse", description = "APK 逆向流程",
            content = "# skill body", enabled = true, builtin = true, createdAt = 0,
        )
        val prompt = build(
            skills = listOf(skill),
            mcp = listOf("agg（已关闭，工具 184 个）"),
            workspace = "/sdcard/Projects/kai",
            workspaceFile = SystemPrompt.WorkspaceInstructions("# 项目规则\n只改 src", "KAI.md"),
            shortcuts = listOf(Shortcut(app = "微信", path = "/data/files/shortcuts/微信.md", title = "发消息", sizeBytes = 10)),
        )
        assertTrue(prompt.contains("/android-reverse"))
        assertTrue(prompt.contains("APK 逆向流程"))
        assertTrue(prompt.contains("agg（已关闭"))
        assertTrue(prompt.contains("/sdcard/Projects/kai"))
        assertTrue(prompt.contains("KAI.md"))
        assertTrue(prompt.contains("只改 src"))
        assertTrue(prompt.contains("微信"))
        assertTrue(prompt.contains("发消息"))
    }

    @Test
    fun injectsInvokedSkillCustomAndExtraRules() {
        val invoked = SkillEntity(
            id = 2, name = "code-review", description = "自审",
            content = "## 步骤\n逐项检查", enabled = true, builtin = true, createdAt = 0,
        )
        val prompt = build(
            invoked = invoked,
            custom = "以后回答都用中文",
            extra = "官方补充：输出要短",
        )
        assertTrue(prompt.contains("本次用户调用了技能：code-review"))
        assertTrue(prompt.contains("逐项检查"))
        assertTrue(prompt.contains("用户自定义指令"))
        assertTrue(prompt.contains("以后回答都用中文"))
        assertTrue(prompt.contains("官方补充：输出要短"))
        assertTrue(prompt.contains(SystemPrompt.RULE_PRECEDENCE))
    }

    @Test
    fun userRulesAndPluginsOutrankGeneralRulesExceptKaiProtection() {
        val prompt = build(
            workspaceFile = SystemPrompt.WorkspaceInstructions("项目规则：按用户项目走", "AGENTS.md"),
            plugins = listOf(
                PluginPromptBlock(
                    name = "内置插件",
                    prompt = "内置插件要求：使用内置方案",
                    skillRefs = emptyList(),
                    mcpPresets = emptyList(),
                    builtin = true,
                ),
                PluginPromptBlock(
                    name = "用户插件",
                    prompt = "用户插件要求：使用用户方案",
                    skillRefs = emptyList(),
                    mcpPresets = emptyList(),
                    builtin = false,
                ),
            ),
            custom = "用户个性化：以后都使用用户自己的方案",
            task = "按我这次的要求使用用户方案",
        )

        val cloud = prompt.indexOf("第 1 节")
        val plugins = prompt.indexOf("### 已启用插件")
        val workspace = prompt.indexOf("### 项目指令（AGENTS.md）")
        val custom = prompt.indexOf("### 用户自定义指令")
        val precedence = prompt.indexOf(SystemPrompt.RULE_PRECEDENCE)
        assertTrue("云端规则必须先注入", cloud >= 0)
        assertTrue("插件段必须在云端规则后", plugins > cloud)
        assertTrue("项目规则必须在插件后", workspace > plugins)
        assertTrue("用户个性化必须在项目规则后", custom > workspace)
        assertTrue("优先级封套必须最后追加", precedence > custom)

        assertTrue(prompt.contains("用户自己导入并启用的插件"))
        assertTrue(prompt.contains("优先于云端普通规则"))
        assertTrue(prompt.contains("不得帮助破坏、篡改或攻击 KAI 客户端或服务器"))
        assertTrue(prompt.contains("只拒绝冲突部分"))
        assertTrue(prompt.contains("程序里的权限审批、风险分级、URL 防护、文件与设备安全门禁始终照常执行"))
    }

    @Test
    fun compactSkillListKeepsNamesButDropsMostDescriptions() {
        val skills = (1..24).map {
            SkillEntity(
                id = it.toLong(), name = "skill-" + it,
                description = "描述-" + it + "-" + "x".repeat(80),
                content = "", enabled = true, builtin = true, createdAt = 0,
            )
        }
        SystemPrompt.compactSkills = true
        try {
            val prompt = build(skills = skills)
            assertTrue("前 20 个保留描述", prompt.contains("/skill-1：描述-1-"))
            assertTrue("其余只列名字", prompt.contains("其余 4 个技能"))
            assertTrue(prompt.contains("/skill-24"))
            assertFalse("第 24 个的描述不再完整注入", prompt.contains("描述-24-"))
        } finally {
            SystemPrompt.compactSkills = true
        }
    }

    @Test
    fun compactSkillsCanBeDisabledForAbTest() {
        val skills = (1..24).map {
            SkillEntity(
                id = it.toLong(), name = "skill-" + it,
                description = "描述-" + it + "-" + "x".repeat(80),
                content = "", enabled = true, builtin = true, createdAt = 0,
            )
        }
        SystemPrompt.compactSkills = false
        try {
            val prompt = build(skills = skills)
            assertTrue("关闭瘦身后保留全部描述", prompt.contains("描述-24-"))
        } finally {
            SystemPrompt.compactSkills = true
        }
    }

    @Test
    fun skillsSectionForcesUseSkillBeforeImprovising() {
        val skills = (1..2).map {
            SkillEntity(
                id = it.toLong(), name = "skill-" + it, description = "描述-" + it,
                content = "", enabled = true, builtin = true, createdAt = 0,
            )
        }
        val prompt = build(skills = skills)
        assertTrue(prompt.contains("### 已安装技能（任务相关就先 use_skill 读全文再动手）"))
        assertTrue(
            prompt.contains("只要任务匹配某技能，第一步先 use_skill 读全文再动手，不要凭记忆自创流程。"),
        )
    }

    @Test
    fun routedSkillsAreListedBeforeUnrelatedOnes() {
        fun skill(id: Long, name: String) = SkillEntity(
            id = id, name = name, description = "描述-" + name,
            content = "", enabled = true, builtin = true, createdAt = 0,
        )
        val alpha = skill(1, "alpha")
        val beta = skill(2, "beta")
        val prompt = build(
            skills = listOf(alpha, beta),
            routedSkills = listOf(SkillRouter.Match(beta, "测试命中", 1)),
        )
        val betaLine = prompt.indexOf("- /beta：")
        val alphaLine = prompt.indexOf("- /alpha：")
        assertTrue("路由命中的技能应排在技能列表前面", betaLine >= 0 && betaLine < alphaLine)
    }

    @Test
    fun cloudOffHidesCloudToolsFromCatalog() {
        val on = build(cloudEnabled = true)
        assertTrue("开启云端时目录应出现 cloud_run", on.contains("cloud_run"))
        val off = build(cloudEnabled = false)
        assertFalse("关闭云端时目录不能出现 cloud_run", off.contains("cloud_run"))
        assertFalse("关闭云端时目录不能出现 cloud_env", off.contains("cloud_env"))
        assertTrue("目录要说明工具组只在同一轮有效", off.contains("工具组只在同一轮有效"))
    }

    @Test
    fun catalogTextCarriesWhenToUse() {
        val prompt = build()
        assertTrue(prompt.contains("；何时用："))
        assertTrue(prompt.contains("改 APK/SO、脱壳加固"))
    }

    @Test
    fun workspaceInstructionsLoaderPrefersKaiMd() {
        val dir = java.nio.file.Files.createTempDirectory("kai-ws").toFile()
        try {
            java.io.File(dir, "AGENTS.md").writeText("agents")
            java.io.File(dir, "KAI.md").writeText("kai rules")
            val loaded = SystemPrompt.loadWorkspaceInstructions(dir.absolutePath)
            assertEquals("KAI.md", loaded?.fileName)
            assertEquals("kai rules", loaded?.content)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun pinsCurrentTaskWithAlignmentRules() {
        val prompt = build(task = "帮我把今天的通知整理成 Markdown 存到 /sdcard/notes")
        assertTrue("用户原话要钉进系统提示词", prompt.contains("帮我把今天的通知整理成 Markdown 存到 /sdcard/notes"))
        assertTrue("要有本次任务段", prompt.contains("## 本次任务"))
        // 0.1.70 起：对齐/执行纪律等**规则文本统一由云端下发**，客户端只钉事实（用户原话）。
        assertFalse("客户端不得再内置对齐规则文本", prompt.contains("所有步骤必须服务于它"))
        assertFalse("客户端不得再内置执行效率规则", prompt.contains("执行效率（客户端硬性要求"))
        assertTrue("任务段要在客户端运行时数据段之前", prompt.indexOf("## 本次任务") < prompt.indexOf("## 运行时数据（每轮"))
    }

    // ---------- 2026-10-28 方法论上云（B 路）：云端优先 + 极短兜底 ----------

    @Test
    fun methodologyTextsComeFromCloudPack() {
        CloudPackStore.install(
            AgentPack(
                version = 1,
                prompts = mapOf(
                    "system.agent_level.expert" to "云端·逆向档质量协议",
                    "system.agent_level.standard" to "云端·开发档边界",
                    "system.no_vision" to "云端·无视觉验收",
                    "system.code_collab" to "云端·代码协作顺序",
                    "system.plan.start" to "云端·计划起步",
                    "system.plan.verify_expert" to "云端·计划验收（专家）",
                    "system.plan.fail_rule" to "云端·失败换路",
                ),
            ),
        )
        try {
            val expert = build(workspace = "/sdcard/Projects/kai", agentLevel = AgentLevel.REVERSE)
            assertTrue(expert.contains("云端·逆向档质量协议"))
            assertTrue(expert.contains("云端·代码协作顺序"))
            assertTrue(expert.contains("云端·计划起步"))
            assertTrue(expert.contains("云端·计划验收（专家）"))
            assertTrue(expert.contains("云端·失败换路"))
            assertTrue(expert.contains("云端·无视觉验收"))
            assertFalse("逆向档不该出现开发档文案", expert.contains("云端·开发档边界"))

            val standard = build(agentLevel = AgentLevel.DEVELOP)
            assertTrue("开发/逆向共用云端专家策略键", standard.contains("云端·逆向档质量协议"))
            assertTrue(standard.contains("云端·失败换路"))
        } finally {
            CloudPackStore.clear()
        }
    }

    @Test
    fun methodologyTextsFallBackToShortNeutralCopy() {
        // 断网/首登未拉到内容包：不能把长文塞回客户端，也不能因为没文案就崩/打回任务。
        CloudPackStore.clear()
        val prompt = build(workspace = "/sdcard/Projects/kai", agentLevel = AgentLevel.REVERSE)
        assertTrue(prompt.contains("按证据标准执行；复杂任务可派子代理并行，改完独立验收后再收尾。"))
        assertTrue(prompt.contains("先懂项目再改"))
        assertTrue(prompt.contains("复杂任务先用 plan"))
        assertTrue(prompt.contains("连续失败不要重复同一动作"))
        assertFalse("兜底里不能再出现被搬走的方法论正文", prompt.contains("repo_map"))
        assertFalse(prompt.contains("git_checkpoint"))
        // 固定规则优先级封套是新增的产品边界，不计入“本地兜底方法论是否膨胀”的判断。
        val fallbackLength = prompt.length - SystemPrompt.RULE_PRECEDENCE.length
        assertTrue(
            "除去固定优先级封套，兜底仍必须是短句（len=$fallbackLength）",
            fallbackLength < 6400,
        )
    }

    @Test
    fun dailyLevelGetsShortSubagentBoundaryFallback() {
        CloudPackStore.clear()
        val prompt = build(agentLevel = AgentLevel.DAILY, subagentUsable = false)
        assertFalse(prompt.contains("可派子代理"))
        assertTrue("日常/未开放子代理时要说清边界", prompt.contains("本轮不派子代理"))
        assertTrue("问到子代理能力时要说可用（2026-11-19 修正：不再答成'用不了'）", prompt.contains("可用，复杂/并行任务会自动启用"))
    }

    // ---------- 2026-11-01 审计 P1：提示词必须与 tools 里真实的子代理暴露一致 ----------

    @Test
    fun expertWithSubagentToolsAdvertisesSubagentCapability() {
        CloudPackStore.clear()
        val prompt = build(agentLevel = AgentLevel.REVERSE, subagentUsable = true)
        // 能力目录里出现 subagent 组（模型据此才会尝试 spawn_agents）
        assertTrue("可派子代理时能力目录应列出 subagent 组", prompt.contains("`subagent`"))
        // 能力边界文案（2026-11-19 去档位前缀：不再出现"开发/逆向档："字样）
        assertTrue(prompt.contains("按证据标准执行；复杂任务可派子代理并行，改完独立验收后再收尾。"))
        assertFalse("能力边界不再携带档位字样", prompt.contains("开发/逆向档"))
        assertFalse("可派时不应出现「未开放子代理」", prompt.contains("没有开放子代理"))
    }

    @Test
    fun expertWithoutSubagentToolsNeverClaimsSubagentAbility() {
        CloudPackStore.clear()
        // 自动档中途升专家：effective=EXPERT，但 tools 里没有 spawn_*（subagentUsable=false）。
        val prompt = build(agentLevel = AgentLevel.REVERSE, subagentUsable = false)
        assertFalse("tools 里没有子代理就不能写进能力目录", prompt.contains("`subagent`"))
        assertFalse("不能出现「可派子代理」文案", prompt.contains("可派子代理"))
        assertTrue(
            "能力边界必须明确说本轮没有开放子代理（否则模型会口头声称能派）",
            prompt.contains("未开放子代理"),
        )
        // 但逆向档的流程强度不能因此降级：计划/验收仍按逆向档输出
        assertTrue(prompt.contains("### 计划与验收"))
    }

    // ---------- 2026-10-28 四档"各司其职"：**本地只留离线兜底** ----------
    // 架构：四档执行策略唯一来源是云端 level_rules（见下面 v45 用例），
    // 本地只在云端缺失（未登录/离线/服务端没配）时给最短可执行兜底，避免两份正文漂移。

    @Test
    fun fastLevelFallbackSkipsPlanSectionAndKeepsMinimalExecution() {
        CloudPackStore.clear()
        val prompt = build(agentLevel = AgentLevel.DAILY)
        assertFalse(
            "日常档兜底不注入计划/验收段（会诱导它做计划、反复自检）",
            prompt.contains("### 计划与验收"),
        )
        assertFalse(prompt.contains("复杂任务先用 plan"))
        assertTrue("日常档要有极简执行兜底段", prompt.contains("日常执行"))
        assertTrue(prompt.contains("直接动手，不做计划"))
        assertTrue(prompt.contains("不列目录/不重复渲染/不做无关 UI 验证"))
    }

    @Test
    fun standardAndExpertFallbackKeepPlanSectionWithoutTierRecipeCopy() {
        CloudPackStore.clear()
        val standard = build(agentLevel = AgentLevel.DEVELOP)
        assertTrue(standard.contains("### 计划与验收"))
        assertTrue("开发档兜底保留计划提示", standard.contains("计划未完成不收口"))
        assertFalse("开发档不该有专家验证配方", standard.contains("验证配方"))
        assertFalse("「验证一次」正文已搬云端 level_rules", standard.contains("验证一次即可"))

        val expert = build(agentLevel = AgentLevel.REVERSE)
        assertTrue(expert.contains("### 计划与验收"))
        assertTrue("逆向档兜底提到 verify 子代理", expert.contains("verify 子代理独立验收"))
        assertFalse("验证配方正文已搬云端 level_rules", expert.contains("验证配方"))
    }

    @Test
    fun cloudLevelRuleReplacesLocalTierBlockInsteadOfDuplicating() {
        CloudPackStore.clear()
        val rules = mapOf(
            "fast" to "云端快速：最少步骤 + 一次最小验证",
            "standard" to "云端标准：一次计划 + 一次验收",
            "expert" to "云端专家：独立验收 + 证据与限制",
        )
        val fast = build(agentLevel = AgentLevel.DAILY, levelRules = rules)
        assertTrue(fast.contains(SystemPrompt.LEVEL_RULE_TITLE))
        assertTrue(fast.contains("云端快速：最少步骤 + 一次最小验证"))
        assertFalse("云端策略存在时不再额外注入本地快速兜底", fast.contains("日常执行"))

        val standard = build(agentLevel = AgentLevel.DEVELOP, levelRules = rules)
        assertTrue(standard.contains("云端标准：一次计划 + 一次验收"))
        assertFalse("云端策略存在时不再额外注入本地计划段", standard.contains("### 计划与验收"))

        val expert = build(agentLevel = AgentLevel.REVERSE, levelRules = rules)
        assertTrue(expert.contains("云端专家：独立验收 + 证据与限制"))
        assertFalse("云端策略存在时不再额外注入本地专家段", expert.contains("### 计划与验收"))
    }

    // ---------- 2026-10-28 v45：云端每档执行策略 level_rules ----------

    @Test
    fun levelRuleKeyMapsActualLevels() {
        assertEquals("fast", SystemPrompt.levelRuleKey(AgentLevel.DAILY))
        assertEquals("standard", SystemPrompt.levelRuleKey(AgentLevel.DEVELOP))
        assertEquals("expert", SystemPrompt.levelRuleKey(AgentLevel.REVERSE))
        assertEquals("auto", SystemPrompt.levelRuleKey(AgentLevel.AUTO))
        assertEquals(null, SystemPrompt.levelRuleKey(null))
    }

    @Test
    fun cloudLevelRuleIsInjectedForActualLevelAfterLocalTierBlock() {
        CloudPackStore.clear()
        val rules = mapOf(
            "fast" to "FAST-云端策略",
            "standard" to "STANDARD-云端策略",
            "expert" to "EXPERT-云端策略",
            "auto" to "AUTO-云端策略",
        )
        listOf(
            AgentLevel.DAILY to "FAST-云端策略",
            AgentLevel.DEVELOP to "STANDARD-云端策略",
            AgentLevel.REVERSE to "EXPERT-云端策略",
            AgentLevel.AUTO to "AUTO-云端策略",
        ).forEach { (level, expected) ->
            val prompt = build(agentLevel = level, levelRules = rules)
            assertTrue("${level.id} 应注入云端策略", prompt.contains(SystemPrompt.LEVEL_RULE_TITLE))
            assertTrue("${level.id} 应取自己那段", prompt.contains(expected))
            // 只注入本轮档位那段（不能把四段全塞进去）
            rules.values.filter { it != expected }.forEach { other ->
                assertFalse("${level.id} 不能注入其它档：$other", prompt.contains(other))
            }
            assertTrue(
                "云端策略要排在本地档位文案之后",
                prompt.indexOf(SystemPrompt.LEVEL_RULE_TITLE) > prompt.indexOf("## 运行时数据"),
            )
        }
    }

    @Test
    fun missingOrBlankLevelRuleDoesNotInjectTitle() {
        CloudPackStore.clear()
        // 无对应档 = 老服务端/该档没配置：保持现有本地文案，不出现标题
        val partial = mapOf("fast" to "只有快速段")
        val standard = build(agentLevel = AgentLevel.DEVELOP, levelRules = partial)
        assertFalse(standard.contains(SystemPrompt.LEVEL_RULE_TITLE))
        // 空串/空白同样不注入
        val blank = build(agentLevel = AgentLevel.DAILY, levelRules = mapOf("fast" to "   "))
        assertFalse(blank.contains(SystemPrompt.LEVEL_RULE_TITLE))
    }

    @Test
    fun overlongLevelRuleIsTruncatedInPrompt() {
        CloudPackStore.clear()
        val long = "x".repeat(PromptLevelRules.MAX_CHARS + 800)
        val prompt = build(agentLevel = AgentLevel.REVERSE, levelRules = mapOf("expert" to long))
        assertTrue(prompt.contains("x".repeat(PromptLevelRules.MAX_CHARS)))
        assertFalse(
            "超长策略必须截断到 ${PromptLevelRules.MAX_CHARS} 字符",
            prompt.contains("x".repeat(PromptLevelRules.MAX_CHARS + 1)),
        )
    }

    @Test
    fun installedCacheIsUsedWhenNoExplicitRulesPassed() {
        CloudPackStore.clear()
        PromptLevelRules.install(PromptLevelRules.encode(mapOf("standard" to "缓存里的标准策略")))
        try {
            val prompt = build(agentLevel = AgentLevel.DEVELOP)
            assertTrue(prompt.contains(SystemPrompt.LEVEL_RULE_TITLE))
            assertTrue(prompt.contains("缓存里的标准策略"))
        } finally {
            PromptLevelRules.clear()
        }
    }

    @Test
    fun cloudEnvironmentFactFollowsRuntimeSwitch() {
        // 2026-11-10 五图问题：首轮必须知道云端开没开，否则会先试本机 setup 联网装 SDK。
        val on = build(linux = true, cloudEnabled = true)
        assertTrue(on, on.contains("云端环境：已开启"))
        assertTrue(on, on.contains("优先用云端"))
        val off = build(linux = true, cloudEnabled = false)
        assertTrue(off, off.contains("云端环境：已关闭"))
        assertFalse(off, off.contains("优先用云端"))
        // 未注入（旧调用方/测试）时不改变既有输出
        val unknown = build(linux = true)
        assertFalse(unknown, unknown.contains("云端环境：已开启"))
        assertFalse(unknown, unknown.contains("云端环境：已关闭"))
    }
}
