package com.mobileagent.agent.prompt

import com.mobileagent.agent.AgentLevel
import com.mobileagent.agent.ChatMode
import com.mobileagent.agent.SystemPrompt
import com.mobileagent.data.db.SkillEntity
import com.mobileagent.data.remote.PromptLevelRules
import com.mobileagent.data.repo.CloudPackStore
import com.mobileagent.experience.Experience
import com.mobileagent.experience.Shortcut
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.security.MessageDigest

/**
 * P1.2 系统提示词段落化的**黄金基线对账**：重构前后 `SystemPrompt.build()` 输出必须逐字节一致。
 *
 * 基线来源：`dist/_prompt_golden_capture.txt`（重构前采集的两个场景完整正文 + SHA-256 + 字符数，
 * CASE1=1882 / CASE2=1267）。这里按那两份正文反推出完全相同的入参，断言：
 * 1) 段落化第一刀：CASE1/CASE2 的 SHA-256 与字符数 == 基线（逐字节等价，= 迁移保持行为）；
 * 2) 第二刀（易变事实移出 system）：CASE1 只少了尾部两个 STEP 段（1882 → 1830），CASE2 无 STEP 段不变；
 * 3) 同参两次 build 的字节完全相同（确定性）；
 * 4) system 里**不再包含**易变事实（历史省略/当前时间），段落里不再有 STEP 段。
 *
 * 隔离说明：黄金基线是在「云端内容包未安装（CloudText 走本地兜底）、极简模式关、技能瘦身开」
 * 的默认环境下采集的；所以在 @Before 里显式清理 [CloudPackStore]/[PromptLevelRules] 并固定两个
 * 全局开关，避免别的测试留下的进程内状态把基线带偏。
 */
class SystemPromptParityTest {

    private var savedMinimalMode = false
    private var savedCompactSkills = true

    @Before
    fun setUp() {
        savedMinimalMode = SystemPrompt.minimalMode
        savedCompactSkills = SystemPrompt.compactSkills
        SystemPrompt.minimalMode = false
        SystemPrompt.compactSkills = true
        CloudPackStore.clear()
        PromptLevelRules.clear()
    }

    @After
    fun tearDown() {
        SystemPrompt.minimalMode = savedMinimalMode
        SystemPrompt.compactSkills = savedCompactSkills
        CloudPackStore.clear()
        PromptLevelRules.clear()
    }

    // ------------------------------------------------------------------ 黄金场景

    /** 黄金基线的一份入参场景（P1.2 后 droppedCount/currentTime 已不属于 system 入参）。 */
    private data class Scenario(
        val deviceInfo: String,
        val skills: List<SkillEntity>,
        val invokedSkill: SkillEntity?,
        val customInstructions: String?,
        val workspacePath: String?,
        val homePath: String,
        val workspaceInstructions: SystemPrompt.WorkspaceInstructions?,
        val mode: ChatMode,
        val agentLevelFact: String,
        val agentLevel: AgentLevel,
        val subagentUsable: Boolean,
        val membershipActive: Boolean,
        val mcpCatalog: List<String>,
        val experience: Experience,
        val memoryEnabled: Boolean,
        val canSeeScreen: Boolean,
        val userImagesPresent: Boolean,
        val shortcuts: List<Shortcut>,
        val linuxEnvInstalled: Boolean,
        val cloudBaseRules: String,
        val cloudExtraRules: String?,
        val longTermMemory: String?,
        val longTermMemoryPath: String?,
        val currentTask: String,
        val domainHint: String?,
    ) {
        /** 真实入口：`SystemPrompt.build()`（生产调用链用的就是它）。 */
        fun render(): String = SystemPrompt.build(
            deviceInfo = deviceInfo,
            skills = skills,
            invokedSkill = invokedSkill,
            routedSkills = emptyList(),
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
            cloudBaseRules = cloudBaseRules,
            cloudExtraRules = cloudExtraRules,
            // 显式给 level_rules：不依赖进程内缓存（单测/调试本来就走这个入参）。
            cloudLevelRules = CLOUD_LEVEL_RULES,
            longTermMemory = longTermMemory,
            longTermMemoryPath = longTermMemoryPath,
            currentTask = currentTask,
            domainHint = domainHint,
        )

        /** 段落视图：给段落结构/稳定性断言用。 */
        fun sections(): List<PromptSection> = SystemPrompt.buildSections(
            cloudRules = cloudBaseRules.trim(),
            deviceInfo = deviceInfo,
            skills = skills,
            invokedSkill = invokedSkill,
            routedSkills = emptyList(),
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
            cloudLevelRules = CLOUD_LEVEL_RULES,
            longTermMemory = longTermMemory,
            longTermMemoryPath = longTermMemoryPath,
            currentTask = currentTask,
            domainHint = domainHint,
        )
    }

    private fun case1(): Scenario = Scenario(
        deviceInfo = "设备：Pixel9 (Android 15)，屏幕 1080x2376，电量 85%",
        skills = listOf(
            SkillEntity(
                id = 1, name = "android-reverse", description = "Android 逆向工作流",
                content = "", createdAt = 0L,
            ),
            SkillEntity(
                id = 2, name = "web-reverse", description = "Web 逆向",
                content = "", createdAt = 0L,
            ),
        ),
        invokedSkill = null,
        customInstructions = "用户自定义：回复要短",
        workspacePath = "/sdcard/Download",
        homePath = "/sdcard/KAI",
        workspaceInstructions = SystemPrompt.WorkspaceInstructions("项目规则：先读再改", "AGENTS.md"),
        mode = ChatMode.DEFAULT,
        agentLevelFact = "开发档：先做出来再验证",
        agentLevel = AgentLevel.DEVELOP,
        subagentUsable = true,
        membershipActive = true,
        mcpCatalog = listOf("github：GitHub 工具集"),
        experience = Experience(
            preferences = listOf("偏好：中文回复"),
            corrections = listOf("纠正：不要用 emoji"),
        ),
        memoryEnabled = true,
        canSeeScreen = false,
        userImagesPresent = false,
        shortcuts = listOf(
            Shortcut(
                app = "微信",
                path = "/sdcard/KAI/shortcuts/微信.md",
                title = "打开微信并进入聊天",
                sizeBytes = 0L,
            ),
        ),
        linuxEnvInstalled = true,
        cloudBaseRules = "## 云端基础规则\nRULE-BASE-LINE-1\nRULE-BASE-LINE-2",
        cloudExtraRules = "EXTRA-RULE-LINE",
        longTermMemory = "MEMORY：用户喜欢简洁",
        longTermMemoryPath = "/data/user/0/com.KAI.ai/files/memory/MEMORY.md",
        currentTask = "把 /sdcard/Download 里的 hello.txt 改成 hi",
        domainHint = "代码/文件类任务：先读后改",
    )

    private fun case2(): Scenario = Scenario(
        deviceInfo = "设备：Pixel9 (Android 15)",
        skills = emptyList(),
        invokedSkill = SkillEntity(
            id = 3, name = "reverse", description = "逆向技能",
            content = "逆向技能全文", createdAt = 0L,
        ),
        customInstructions = null,
        workspacePath = null,
        homePath = "/sdcard/KAI",
        workspaceInstructions = null,
        mode = ChatMode.PLAN,
        agentLevelFact = "逆向档：先取证后验证",
        agentLevel = AgentLevel.REVERSE,
        subagentUsable = false,
        membershipActive = true,
        mcpCatalog = emptyList(),
        experience = Experience(),
        memoryEnabled = false,
        canSeeScreen = true,
        userImagesPresent = true,
        shortcuts = emptyList(),
        linuxEnvInstalled = false,
        cloudBaseRules = "## 云端基础规则B\nBODY-B",
        cloudExtraRules = null,
        longTermMemory = null,
        longTermMemoryPath = null,
        currentTask = "分析这个 APK 的签名",
        domainHint = null,
    )

    // ------------------------------------------------------------------ 1) 逐字节等价

    @Test
    fun `case1 matches golden baseline after moving volatile facts out of system`() {
        val out = case1().render()
        assertEquals("CASE1 字符数必须与黄金基线（去 STEP 后）一致", CASE1_LEN, out.length)
        assertEquals("CASE1 SHA-256 必须与黄金基线（去 STEP 后）一致", CASE1_SHA, sha256Hex(out))
    }

    @Test
    fun `case2 matches golden baseline bytes`() {
        val out = case2().render()
        assertEquals("CASE2 字符数必须与黄金基线一致", CASE2_LEN, out.length)
        assertEquals("CASE2 SHA-256 必须与黄金基线一致（逐字节等价）", CASE2_SHA, sha256Hex(out))
    }

    // ------------------------------------------------------------------ 2) 确定性

    @Test
    fun `same params render identical bytes twice`() {
        for (scenario in listOf(case1(), case2())) {
            val first = scenario.render()
            val second = scenario.render()
            assertArrayEquals(
                first.toByteArray(Charsets.UTF_8),
                second.toByteArray(Charsets.UTF_8),
            )
        }
    }

    // ------------------------------------------------------------------ 3) 易变事实已移出 system

    @Test
    fun `system prompt no longer contains volatile runtime facts`() {
        val prompt = case1().render()
        assertFalse(
            "历史省略已改为消息尾部运行时快照，不再进 system",
            prompt.contains("对话记录已被省略"),
        )
        assertFalse(
            "当前时间已改为消息尾部运行时快照，不再进 system",
            prompt.contains("### 当前时间"),
        )
    }

    @Test
    fun `sections carry no step stability anymore`() {
        val sections = case1().sections()
        assertTrue(
            "P1.2 后 system 段落里不应再有 STEP 段（易变事实走消息尾部）",
            sections.none { it.stability == PromptStability.STEP },
        )
    }

    // ------------------------------------------------------------------ 4) 段落结构契约

    @Test
    fun `case1 keeps stable prefix first and run facts after`() {
        val sections = case1().sections()
        assertEquals(
            listOf(
                // STABLE：稳定前缀
                "cloud.rules", "current.task", "domain.hint",
                // RUN：每轮冻结的运行时事实
                "runtime.facts", "device.env", "mcp.catalog", "workspace", "code.collab",
                "level.strategy", "mode.pack", "workspace.instructions", "capability.catalog", "skills",
                "shortcuts", "experience", "long.memory", "cloud.extra.rules", "custom.instructions",
                "rule.precedence",
            ),
            sections.map { it.name },
        )
        assertEquals(
            listOf(
                PromptStability.STABLE, PromptStability.STABLE, PromptStability.STABLE,
            ) + List(16) { PromptStability.RUN },
            sections.map { it.stability },
        )
        // STABLE 必须连续出现在最前（缓存前缀的前提）
        assertEquals(3, sections.indexOfFirst { it.stability != PromptStability.STABLE })
        // order 严格递增 == 渲染顺序（装配按 order 排序）
        assertEquals(sections.map { it.order }.sorted(), sections.map { it.order })
        assertEquals(sections.map { it.order }.distinct().size, sections.size)
        // 稳定前缀 = 前 3 段渲染量（供未来 cache_control 断点使用）
        val assembled = PromptAssembler.assemble(sections)
        assertEquals(
            sections.take(3).sumOf { it.text.length } + 2 * PromptAssembler.SEPARATOR.length,
            assembled.stablePrefixChars,
        )
    }

    // ------------------------------------------------------------------ helpers

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            hex.append(HEX_DIGITS[v ushr 4]).append(HEX_DIGITS[v and 0x0F])
        }
        return hex.toString()
    }

    private companion object {
        /**
         * 基线的两次**有意内容变化**（每次都在这里记录原因，不做"金样一变就刷新"）：
         *
         * 1) P1.2 第二刀：CASE1 = 重构前基线去掉尾部两个 STEP 段（历史省略/当前时间）：
         *    1882 −（2+23+2+25=52）= 1830；CASE2 无 STEP 段，保持 1267。
         * 2) P1.3 第一步（2026-11-07 团队共享任务板）：`ToolCatalog` 新增 `team` 组，
         *    能力目录（capability.catalog 段）多一行组说明 → 两个场景都 +62 字符：
         *    CASE1 1830 → 1892、CASE2 1267 → 1329（SHA 同步更新；断言测的是"除了这行组说明，
         *    其余提示词逐字节未变"）。
         * 3) P1.3 第三步（2026-11-07 定时任务 rrule）：`ToolCatalog` 新增 `schedule` 组，
         *    能力目录再 +53 字符：CASE1 1892 → 1945、CASE2 1329 → 1382（SHA 同步更新）。
         * 4) 2026-11-07 第十八轮（模式=领域能力包）：新增 RUN 段 `mode.pack`（逆向能力包+执行协议最大）→
     *    CASE1 1962→2445（+483），CASE2 1374→2597（+1223）；SHA 同步更新。只在对应模式付这份 token。
 *    2026-11-09 云端能力目录（build 组 hint）再 +48 字符：CASE1 2485→2533、CASE2 2688→2736（SHA 同步更新）。
 *    2026-11-09 改名“云端环境”（+2 字符）：CASE1 2535、CASE2 2738（SHA 同步更新）。
 *    2026-11-09 新增原生编译工具（build 组 hint 改“构建/原生编译”）：CASE1 2548、CASE2 2761（SHA 同步更新）。
 *    2026-11-10 技能段标题+use_skill 强制句、技能描述 12→20、能力目录每行补“何时用”、
 *    “工具组只在同一轮有效”说明：CASE1 2717、CASE2 2895（SHA 同步更新）。
     */
        // 2026-11-08 发布前验收：执行模式一行追加"产品事实"兜底（四档/除云同步外全免费），
        // 提示词长度 +40 字符；黄金基线随之更新（逐字节锁定依然生效）。
        // 2026-11-12 云端会话式工作台：build 组多了 cloud_ide，目录行由
        // 「android_build、cloud_run、cloud_env」变成四项（+10 字符）。已逐字核对：
        // 与基线相比**只有**这 10 个字符的差异，没有其它提示词变化，故只更新 CASE2 基线。
        // 2026-11-13：云端能力目录兜底文案补上 cloud_ide（build 组），两个黄金场景各 +10 字符；
        // 正文只差“/cloud_ide”，其余字节不变（逐字节核对过）。
        // 2026-11-16：mem_ops 工具组（mem）进了 ToolCatalog，能力目录多一行 mem 组说明，
        // 两个场景各 +80 字符（2727→2807、2915→2995）。已在 36a1047 基线与当前 HEAD 的
        // 渲染 diff 里逐字核对：唯一差异就是这一行，其余字节不变。当时 mem_ops 提交只跑了
        // 定向测试没跑全量，基线漂移到今天才补记（教训：动 ToolCatalog 必须跑 parity）。
        // 2026-11-19 无档位化收口：①"执行模式：…（四档说明）"改为"执行流程：…"+独立免费口径行；
        // ②"### 执行模式能力边界"→"### 本轮能力边界"，三档文案去掉"开发/逆向档：""日常档："前缀；
        // ③新增一行"对用户永远不要提模式/档位"（真机截图实锤：模型向用户复述档位并引导
        // "去设置切档"，入口已不存在）。CASE1 2807→2872（+65）、CASE2 2995→3059（+64），
        // 差异即以上三处，逐字核对无其它变化。
        // 2026-11-21 用户拍板规则优先级：新增固定 `rule.precedence` 段（正文 287 字符，
        // 加一个段间分隔符共 +289）；两个场景除此之外无其它差异。
        // CASE1 2921→3210、CASE2 3059→3348。
        // 开源脱敏：夹具设备名由真实机型改为通用 "Pixel9"（字符数不变，故 LEN 不变），
        // 逐字节 SHA 按新夹具重算；渲染逻辑本身未改。
        const val CASE1_SHA = "2f7c96f89f1e4e7d6ce86af094bc8adb692e56ab5e1e4ea858fb9a197b02af63"
        const val CASE2_SHA = "61d87127a47771be0f23c05d898df21aa4490cc30fb3cf7caa43d25b45174a59"
        const val CASE1_LEN = 3210
        const val CASE2_LEN = 3348

        /** 与采集时一致的每档云端策略：显式传入，避免依赖进程内缓存（PromptLevelRules.snapshot）。 */
        val CLOUD_LEVEL_RULES = mapOf(
            "standard" to "LEVEL-STANDARD-RULES",
            "expert" to "LEVEL-EXPERT-RULES",
        )

        val HEX_DIGITS = "0123456789abcdef".toCharArray()
    }
}





