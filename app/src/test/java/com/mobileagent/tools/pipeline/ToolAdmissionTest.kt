package com.mobileagent.tools.pipeline

import com.mobileagent.agent.AgentLevel
import com.mobileagent.agent.ChatMode
import com.mobileagent.agent.MembershipGate
import com.mobileagent.agent.ModePolicy
import com.mobileagent.data.repo.EntitlementRepository
import com.mobileagent.tools.AgentRunLevelHolder
import com.mobileagent.tools.RunModeHolder
import com.mobileagent.tools.ToolCatalog
import com.mobileagent.tools.ToolExposure
import com.mobileagent.tools.ToolRegistry
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ToolAdmission] 与**接线前现有行为**的 parity 矩阵（P1.1，2026-11-07）。
 *
 * 这是本任务的核心验收：新 resolver 的每个结论都必须 == 旧判定的组合结果。
 * 旧判定**不复制**进测试当参考实现了事——凡是能直接调真实函数的都直接调：
 * - 暴露：[ToolExposure.isVisible] + [ToolCatalog.isExposed]（接线前 `ToolRegistry.defs()` 的过滤链）；
 * - 计划模式：[ModePolicy.planModeBlockedTool]（接线前 `ToolRegistry.execute()` 用的同一函数）；
 * - 子代理档位：[AgentRunLevelHolder.subagentAllowed]（真实 holder，测试里按预期设档）；
 * - 子代理会员/权益：[MembershipGate] / [ToolCatalog.featureOf] / `EntitlementRepository.Verdict.userMessage`
 *   这些真实常量与真实渲染函数。
 *
 * 2026-11-07 已接线（ToolRegistry 走 [ToolAdmission]），ToolRegistry 里的旧内联链已被替换；
 * 本文件从此是**基线快照**：以后想改准入语义，必须先改这里记录的旧事实并有意识地更新，
 * 不允许"实现和参考一起改"把回归静默掉。
 *
 * 只有两处"规则"是测试里显式记录的（因为它们在旧 [ToolRegistry] 里是内联字符串/集合，不是可调用函数）：
 * - `LEGACY_HARD_BLOCK_REASONS`：接线前 `ToolRegistry.execute()` 的 `hardBlockReasons`；
 * - `LEGACY_MEMORY_DISABLED_MESSAGE` / `LEGACY_SUBAGENT_STALE_MESSAGE`：两处内联拒绝文案。
 * 它们同时由 `classification constants pin the legacy truth` 这条测试与 ToolAdmission 的常量对齐，
 * 以后旧行为改了（比如把内联逻辑抽走）就必须同步这两处，否则会红。
 */
class ToolAdmissionTest {

    private companion object {
        // 生产里真实的界面工具名（ToolRegistry.uiMap.keys 的子集，含截图/点击/输入/打开类）。
        val UI_TOOLS: Set<String> = setOf(
            "dump_screen", "screenshot", "tap", "swipe", "input_text",
            "open_app", "press_key", "list_apps", "open_deep_link",
        )

        val ALL_GROUPS: Set<String> = ToolCatalog.GROUPS.keys

        /** 覆盖：核心 / 常驻 / 各扩展组 / 记忆 / 子代理 / 未归类新工具 / 动态 MCP 的代表工具。 */
        val TOOLS: List<String> = listOf(
            // 核心
            "run_shell", "read_file", "write_file", "use_tools", "plan", "present",
            // 常驻（验证/网页/后台虚拟屏）
            "preview_html", "browser_open", "browser_screenshot",
            "backdisplay_open", "backdisplay_screenshot",
            // 扩展组
            "apk_analyze", "apk_repack_lab", "spawn_agent", "spawn_agents", "apply_draft",
            "remember_preference", "memory_write", "git_status", "terminal_open",
            "browser_click", "accept_check",
            // 界面工具
            "tap", "screenshot",
            // fail-open：未归类的新工具 / 动态 MCP 工具（不在计划模式白名单 → fail-closed）
            "brand_new_tool_2027", "mcp__some_server__danger",
        )

        /** 接线前 `ToolRegistry.execute()` 里的旧 `hardBlockReasons`（测试侧"旧事实"，与注释中的来源行号对应）。 */
        val LEGACY_HARD_BLOCK_REASONS: Set<String> =
            setOf("plan_required", "quota_exceeded", "disabled", "revoked", "expired")

        /** 接线前 `ToolRegistry.execute()` 里的旧内联文案。 */
        const val LEGACY_SUBAGENT_STALE_MESSAGE: String =
            "子代理需要先在线校验会员授权（长任务里授权快照会过期）。请检查网络后重试，或到「我的」下拉刷新会员状态。"

        /** 接线前 `ToolRegistry.executeUnchecked()` 里的旧内联文案。 */
        const val LEGACY_MEMORY_DISABLED_MESSAGE: String =
            "记忆功能当前是关闭的（设置 → 记忆）。已跳过，没有记录任何内容。"

        /** 每个 case 一个独立会话 id，避免 AgentRunLevelHolder 串味。 */
        val CONV_IDS = AtomicLong(9_000L)
    }

    // ==================================================================================
    // 旧判定（参考实现）：能调真实函数的全部直接调；只有内联规则用测试侧常量
    // ==================================================================================

    /** 接线前旧暴露判定：`ToolRegistry.defs()` 的两步过滤链（真实函数调用）。 */
    private fun legacyExpose(name: String, ctx: ToolRuntimeContext): Boolean =
        ToolExposure.isVisible(
            name = name,
            uiToolNames = ctx.uiToolNames,
            uiUsable = ctx.uiUsable,
            memoryTools = ctx.memoryToolNames,
            memoryOn = ctx.memoryEnabled,
            backgroundVerifyOn = ctx.backgroundVerifyOn,
        ) && ToolCatalog.isExposed(name, ctx.enabledGroups)

    /**
     * 接线前旧执行判定：`ToolRegistry.execute()` 准入链的逐分支组合（顺序 = 源码顺序，顺序本身是行为）。
     *
     * 注意：会员判定用调用方补刷后的布尔（`entitlements.canUseSubagentTools()` 结果，JVM 里造不出
     * 真实 Repository），与 wiring 的输入口径一致；档位判定走真实 [AgentRunLevelHolder]。
     */
    private fun legacyDispatch(name: String, ctx: ToolRuntimeContext, convId: Long): ToolDispatchDecision {
        // ① 计划模式（PLAN && 本轮未确认）
        if (ctx.modePlan && !ctx.planConfirmed) {
            ModePolicy.planModeBlockedTool(name, ctx.argumentsJson)?.let {
                return ToolDispatchDecision.Denied(it)
            }
        }
        // ② 子代理：档位（专家/自动升专家）。2026-11-07 全免费后不再有会员门禁。
        if (name in ToolRegistry.SUBAGENT_ONLY_TOOLS && !AgentRunLevelHolder.subagentAllowed(convId)) {
            return ToolDispatchDecision.Denied(AgentRunLevelHolder.SUBAGENT_LOCKED_MESSAGE)
        }
        // ③ 权益（声明式 featureOf；只有明确未授权原因硬拦）
        val feature = ToolCatalog.featureOf(name)
        if (feature != null) {
            val verdict = ctx.featureVerdict(feature)
            if (verdict != null && !verdict.ok && verdict.reason in LEGACY_HARD_BLOCK_REASONS) {
                return ToolDispatchDecision.Denied(
                    "[需要授权] " + verdict.userMessage + "（" + verdict.reason + "）",
                )
            }
        }
        // ⑤ 记忆开关（executeUnchecked 里的硬拒）
        if (name in ctx.memoryToolNames && !ctx.memoryEnabled) {
            return ToolDispatchDecision.Denied(LEGACY_MEMORY_DISABLED_MESSAGE)
        }
        return ToolDispatchDecision.Admitted
    }

    // ==================================================================================
    // parity 断言工具
    // ==================================================================================

    private fun newCtx(
        uiUsable: Boolean = true,
        memoryEnabled: Boolean = false,
        backgroundVerifyOn: Boolean = false,
        enabledGroups: Set<String> = emptySet(),
        modePlan: Boolean = false,
        planConfirmed: Boolean = false,
        subagentLevelAllowed: Boolean = false,
        subagentEntitled: Boolean = false,
        isMember: Boolean = false,
        argumentsJson: String = "{}",
        memoryToolNames: Set<String> = ToolRegistry.MEMORY_TOOLS,
        featureVerdict: (String) -> ToolFeatureVerdict? = { null },
    ): ToolRuntimeContext = ToolRuntimeContext(
        uiToolNames = UI_TOOLS,
        modePlan = modePlan,
        planConfirmed = planConfirmed,
        memoryEnabled = memoryEnabled,
        backgroundVerifyOn = backgroundVerifyOn,
        uiUsable = uiUsable,
        enabledGroups = enabledGroups,
        subagentLevelAllowed = subagentLevelAllowed,
        subagentEntitled = subagentEntitled,
        isMember = isMember,
        argumentsJson = argumentsJson,
        memoryToolNames = memoryToolNames,
        featureVerdict = featureVerdict,
    )

    private fun assertExposureParity(name: String, ctx: ToolRuntimeContext) {
        val expected = legacyExpose(name, ctx)
        val actual = ToolAdmission.resolveExposure(name, ctx)
        assertEquals(
            "暴露判定与 ToolRegistry.defs() 现行过滤链不一致：$name（ctx=$ctx）",
            expected,
            actual is ToolVisibility.Visible,
        )
    }

    private fun assertDispatchParity(name: String, ctx: ToolRuntimeContext) {
        val convId = CONV_IDS.incrementAndGet()
        AgentRunLevelHolder.set(convId, if (ctx.subagentLevelAllowed) AgentLevel.DEVELOP else AgentLevel.DAILY)
        // RunModeHolder 语义：set() 会重置 planConfirmed，所以先 set 再 mark
        RunModeHolder.set(convId, if (ctx.modePlan) ChatMode.PLAN else ChatMode.DEFAULT)
        if (ctx.planConfirmed) RunModeHolder.markPlanConfirmed(convId)
        try {
            // 输入映射本身也要对：admission 收到的布尔必须 == 真实 holder 的判定
            assertEquals(
                "subagentLevelAllowed 必须与 AgentRunLevelHolder.subagentAllowed 同口径",
                AgentRunLevelHolder.subagentAllowed(convId),
                ctx.subagentLevelAllowed,
            )
            assertEquals(
                "modePlan 必须与 RunModeHolder.get() == ChatMode.PLAN 同口径",
                RunModeHolder.get(convId) == ChatMode.PLAN,
                ctx.modePlan,
            )
            assertEquals(
                "planConfirmed 必须与 RunModeHolder.planConfirmed 同口径",
                RunModeHolder.planConfirmed(convId),
                ctx.planConfirmed,
            )
            assertEquals(
                "执行准入与 ToolRegistry.execute() 现行链不一致：$name（ctx=$ctx）",
                legacyDispatch(name, ctx, convId),
                ToolAdmission.resolveDispatch(name, ctx),
            )
        } finally {
            AgentRunLevelHolder.clear(convId)
            RunModeHolder.clear(convId)
        }
    }

    private fun hiddenReason(name: String, ctx: ToolRuntimeContext): ToolHiddenReason? =
        (ToolAdmission.resolveExposure(name, ctx) as? ToolVisibility.Hidden)?.reason

    // ==================================================================================
    // 1. 暴露视角 parity 矩阵
    // ==================================================================================

    @Test
    fun `exposure parity matrix over switches and groups`() {
        val groupSets = listOf(
            emptySet<String>(),
            setOf("reverse"),
            setOf("browser", "memory"),
            ALL_GROUPS,
        )
        var compared = 0
        for (uiUsable in listOf(true, false)) {
            for (memoryEnabled in listOf(true, false)) {
                for (backgroundVerifyOn in listOf(true, false)) {
                    for (groups in groupSets) {
                        val ctx = newCtx(
                            uiUsable = uiUsable,
                            memoryEnabled = memoryEnabled,
                            backgroundVerifyOn = backgroundVerifyOn,
                            enabledGroups = groups,
                        )
                        TOOLS.forEach { name ->
                            assertExposureParity(name, ctx)
                            compared++
                        }
                    }
                }
            }
        }
        // 矩阵规模兜底：别让以后有人"简化"成 3 条断言还以为在跑 parity
        assertEquals(TOOLS.size * 2 * 2 * 2 * 4, compared)
    }

    // ==================================================================================
    // 2. 执行视角 parity 矩阵
    // ==================================================================================

    @Test
    fun `dispatch parity matrix over plan mode and tool classification`() {
        val shellArgs = listOf(
            """{"command":"ls -la /sdcard"}""", // 静态只读 → 放行
            """{"command":"cat build.gradle.kts"}""", // 静态只读 → 放行
            """{"command":"rm -rf /sdcard/x"}""", // 写 → 拒绝
            """{"command":"bash -c 'ls'"}""", // 解释器包装 → 拒绝
            "not-json", // 非法 JSON：保守拒绝
        )
        val names = buildList {
            addAll(ModePolicy.PLAN_READ_ONLY_TOOLS)
            addAll(ModePolicy.SIDE_EFFECT_TOOLS)
            add("brand_new_tool_2027")
            add("mcp__some_server__danger")
            add("run_shell")
        }
        for (modePlan in listOf(true, false)) {
            for (planConfirmed in listOf(true, false)) {
                for (args in shellArgs) {
                    val ctx = newCtx(
                        modePlan = modePlan,
                        planConfirmed = planConfirmed,
                        argumentsJson = args,
                    )
                    names.forEach { name -> assertDispatchParity(name, ctx) }
                }
            }
        }
    }

    @Test
    fun `dispatch parity matrix over memory switch`() {
        for (memoryEnabled in listOf(true, false)) {
            val ctx = newCtx(memoryEnabled = memoryEnabled)
            ToolRegistry.MEMORY_TOOLS.forEach { name ->
                assertDispatchParity(name, ctx)
                assertExposureParity(name, ctx)
            }
        }
    }

    // ==================================================================================
    // 3. 子代理档位 + 会员锁
    // ==================================================================================

    @Test
    fun `subagent gate parity over level only after free policy`() {
        val groups = setOf("subagent", "build")
        for (levelAllowed in listOf(true, false)) {
            for (entitled in listOf(true, false)) {
                for (isMember in listOf(true, false)) {
                    val ctx = newCtx(
                        enabledGroups = groups,
                        subagentLevelAllowed = levelAllowed,
                        subagentEntitled = entitled,
                        isMember = isMember,
                    )
                    // 全工具集 parity（不止子代理：确认别把其它工具误伤）
                    TOOLS.forEach { name ->
                        assertDispatchParity(name, ctx)
                    }
                    // 子代理三个工具：2026-11-07 起只看档位，会员/权益布尔不参与判定。
                    ToolRegistry.SUBAGENT_ONLY_TOOLS.forEach { name ->
                        val decision = ToolAdmission.resolveDispatch(name, ctx)
                        if (!levelAllowed) {
                            assertEquals(
                                ToolDispatchDecision.Denied(AgentRunLevelHolder.SUBAGENT_LOCKED_MESSAGE),
                                decision,
                            )
                        } else {
                            assertEquals("子代理已免费：会员/权益布尔不应再拦", ToolDispatchDecision.Admitted, decision)
                        }
                    }
                }
            }
        }
    }

    // ==================================================================================
    // 4. 权益 hard-block（声明式 featureOf）
    // ==================================================================================

    @Test
    fun `entitlement parity over every verdict reason and monetized tool`() {
        // 用真实的 EntitlementRepository.Verdict 渲染文案（不复制 userMessage 的映射表）
        val verdicts = listOf(
            EntitlementRepository.Verdict(ok = true, reason = "ok"),
            EntitlementRepository.Verdict(ok = false, reason = "plan_required"),
            EntitlementRepository.Verdict(ok = false, reason = "quota_exceeded"),
            EntitlementRepository.Verdict(ok = false, reason = "disabled"),
            EntitlementRepository.Verdict(ok = false, reason = "revoked"),
            EntitlementRepository.Verdict(ok = false, reason = "expired"),
            // 软锁：现状 fail-open（断网/未登录/快照过期不能把工具全废掉）
            EntitlementRepository.Verdict(ok = false, reason = "offline"),
            EntitlementRepository.Verdict(ok = false, reason = "stale"),
            EntitlementRepository.Verdict(ok = false, reason = "unauthenticated"),
            EntitlementRepository.Verdict(ok = false, reason = "someone_new_reason"),
        )
        assertTrue(
            "parity 必须覆盖所有现行 hard-block 原因",
            LEGACY_HARD_BLOCK_REASONS.all { r -> verdicts.any { it.reason == r } },
        )
        ToolCatalog.FEATURE_OF_TOOL.forEach { (toolName, feature) ->
            verdicts.forEach { verdict ->
                val rendered = verdict.userMessage(ToolCatalog.featureLabel(feature))
                val ctx = newCtx(
                    enabledGroups = ALL_GROUPS,
                    // 子代理工具要越过档位/会员门禁才能走到权益门禁（与真实执行顺序一致）
                    subagentLevelAllowed = true,
                    subagentEntitled = true,
                    featureVerdict = { asked ->
                        if (asked == feature) {
                            ToolFeatureVerdict(
                                ok = verdict.ok,
                                reason = verdict.reason,
                                userMessage = rendered,
                            )
                        } else {
                            null
                        }
                    },
                )
                assertDispatchParity(toolName, ctx)

                // 额外显式断言（防止参考实现与实现同时写错）
                val decision = ToolAdmission.resolveDispatch(toolName, ctx)
                val hardBlocked = !verdict.ok && verdict.reason in LEGACY_HARD_BLOCK_REASONS
                if (hardBlocked) {
                    assertEquals(
                        ToolDispatchDecision.Denied("[需要授权] $rendered（${verdict.reason}）"),
                        decision,
                    )
                } else {
                    assertEquals(ToolDispatchDecision.Admitted, decision)
                }
            }
        }
    }

    // ==================================================================================
    // 5. 两个视角的独立性（本任务硬性要求：按现状，不要合并成一个布尔）
    // ==================================================================================

    @Test
    fun `plan mode exposes tools but denies dispatch`() {
        val ctx = newCtx(modePlan = true, planConfirmed = false, enabledGroups = ALL_GROUPS)
        // 现状：暴露层不感知计划模式 → 写盘工具仍在 schema 里
        assertTrue(ToolAdmission.resolveExposure("write_file", ctx) is ToolVisibility.Visible)
        assertTrue(ToolAdmission.resolveExposure("apply_patch", ctx) is ToolVisibility.Visible)
        // 执行时被 ModePolicy 拒（文案原样）
        assertEquals(
            ToolDispatchDecision.Denied(ModePolicy.planModeBlockedTool("write_file", "{}")!!),
            ToolAdmission.resolveDispatch("write_file", ctx),
        )
        // 只读工具放行
        assertEquals(ToolDispatchDecision.Admitted, ToolAdmission.resolveDispatch("read_file", ctx))
        // run_shell：只读命令放行、写命令拒绝
        val readOnlyShell = ctx.copy(argumentsJson = """{"command":"ls -la /sdcard"}""")
        assertEquals(ToolDispatchDecision.Admitted, ToolAdmission.resolveDispatch("run_shell", readOnlyShell))
        val writeShell = ctx.copy(argumentsJson = """{"command":"mkdir -p /sdcard/x"}""")
        assertTrue(ToolAdmission.resolveDispatch("run_shell", writeShell) is ToolDispatchDecision.Denied)
        // 用户确认计划后，本轮剩余步骤放行
        val confirmed = ctx.copy(planConfirmed = true)
        assertEquals(ToolDispatchDecision.Admitted, ToolAdmission.resolveDispatch("write_file", confirmed))
    }

    @Test
    fun `hidden tools are not disabled`() {
        // 现状：execute() 不检查"是否暴露" → 隐藏 ≠ 禁用（ToolCatalog 注释同义）
        val groupOff = newCtx(enabledGroups = emptySet(), subagentLevelAllowed = true)
        assertTrue(ToolAdmission.resolveExposure("apk_analyze", groupOff) is ToolVisibility.Hidden)
        assertEquals(ToolDispatchDecision.Admitted, ToolAdmission.resolveDispatch("apk_analyze", groupOff))

        val backDisplayOff = newCtx(backgroundVerifyOn = false)
        assertTrue(ToolAdmission.resolveExposure("backdisplay_open", backDisplayOff) is ToolVisibility.Hidden)
        assertEquals(ToolDispatchDecision.Admitted, ToolAdmission.resolveDispatch("backdisplay_open", backDisplayOff))

        val noUiChannel = newCtx(uiUsable = false)
        assertTrue(ToolAdmission.resolveExposure("tap", noUiChannel) is ToolVisibility.Hidden)
        assertEquals(ToolDispatchDecision.Admitted, ToolAdmission.resolveDispatch("tap", noUiChannel))
    }

    @Test
    fun `hidden reasons map to the layer that hid the tool`() {
        assertEquals(
            ToolHiddenReason.MEMORY_OFF,
            hiddenReason("remember_preference", newCtx(memoryEnabled = false)),
        )
        assertEquals(
            ToolHiddenReason.BACKGROUND_VERIFY_OFF,
            hiddenReason("backdisplay_open", newCtx(backgroundVerifyOn = false)),
        )
        assertEquals(
            ToolHiddenReason.UI_CHANNEL_UNAVAILABLE,
            hiddenReason("tap", newCtx(uiUsable = false)),
        )
        assertEquals(
            ToolHiddenReason.GROUP_NOT_ENABLED,
            hiddenReason("apk_analyze", newCtx(enabledGroups = emptySet())),
        )
        assertNull(hiddenReason("write_file", newCtx()))
        assertEquals(
            ToolHiddenReason.GROUP_NOT_ENABLED,
            hiddenReason("apk_analyze", newCtx(enabledGroups = setOf("browser"))),
        )
    }

    // ==================================================================================
    // 6. resolve() 聚合入口 & 全目录覆盖
    // ==================================================================================

    @Test
    fun `resolve returns both views and delegates to dedicated resolvers`() {
        val ctx = newCtx(modePlan = true, planConfirmed = false, enabledGroups = ALL_GROUPS)
        TOOLS.forEach { name ->
            val result = ToolAdmission.resolve(name, ctx)
            assertEquals(ToolAdmission.resolveExposure(name, ctx), result.visibility)
            assertEquals(ToolAdmission.resolveDispatch(name, ctx), result.dispatch)
            assertEquals(result.visibility is ToolVisibility.Visible, result.expose)
            assertEquals(result.dispatch is ToolDispatchDecision.Admitted, result.admitted)
            assertEquals(result.dispatch is ToolDispatchDecision.Denied, result.denialMessage != null)
        }
        val write = ToolAdmission.resolve("write_file", ctx)
        assertTrue("计划模式下 write_file 仍应暴露（现状）", write.expose)
        assertFalse("但执行必须被拒", write.admitted)
        assertEquals(ModePolicy.planModeBlockedTool("write_file", "{}"), write.denialMessage)
    }

    @Test
    fun `resolve covers every catalog tool without exception`() {
        val allCatalogTools = buildSet {
            addAll(ToolCatalog.CORE)
            addAll(ToolCatalog.ALWAYS_EXPOSED)
            ToolCatalog.GROUPS.values.forEach { addAll(it) }
            addAll(ToolRegistry.SUBAGENT_ONLY_TOOLS)
            addAll(ToolRegistry.MEMORY_TOOLS)
        }
        // 最宽松上下文：全部暴露、全部允许，保证每个工具都能走完整条判定链
        val permissive = newCtx(
            enabledGroups = ALL_GROUPS,
            memoryEnabled = true,
            backgroundVerifyOn = true,
            subagentLevelAllowed = true,
            subagentEntitled = true,
        )
        assertTrue("目录工具数量异常（挂了？）：${allCatalogTools.size}", allCatalogTools.size > 50)
        allCatalogTools.forEach { name ->
            assertExposureParity(name, permissive)
            assertDispatchParity(name, permissive)
            val result = ToolAdmission.resolve(name, permissive)
            // 宽松上下文里，未受权益控制的工具必须放行（核心能力不能被前面几条门禁误伤）
            val feature = ToolCatalog.featureOf(name)
            if (feature == null) {
                assertTrue("$name 在宽松上下文里应放行", result.admitted)
            }
            assertTrue("$name 在宽松上下文里应暴露", result.expose)
        }
    }

    // ==================================================================================
    // 7. 旧事实常量对齐（防"两边一起漂"）
    // ==================================================================================

    @Test
    fun `classification constants pin the legacy truth`() {
        // 分类单一来源仍是 ToolRegistry（本类不复制集合，防止两处漂移）
        assertEquals(ToolRegistry.MEMORY_TOOLS, ToolAdmission.MEMORY_TOOL_NAMES)
        assertEquals(ToolRegistry.SUBAGENT_ONLY_TOOLS, ToolAdmission.SUBAGENT_ONLY_TOOLS)
        // 权益硬拦原因与 ToolRegistry.execute() 现行 hardBlockReasons 一致
        assertEquals(LEGACY_HARD_BLOCK_REASONS, ToolAdmission.HARD_BLOCK_REASONS)
        // 两处内联文案：与 ToolRegistry 现行为逐字一致（抽走时只改这里，不改语义）
        assertEquals(LEGACY_MEMORY_DISABLED_MESSAGE, ToolAdmission.MEMORY_DISABLED_MESSAGE)
        assertEquals(LEGACY_SUBAGENT_STALE_MESSAGE, ToolAdmission.SUBAGENT_MEMBERSHIP_STALE_MESSAGE)
        // 子代理/会员拒绝文案直接复用现有常量（编译期已保证，这里锁"别新编词"）
        assertTrue(AgentRunLevelHolder.SUBAGENT_LOCKED_MESSAGE.contains("开发"))
        assertTrue(MembershipGate.SUBAGENT_LOCKED_MESSAGE.contains("会员"))
    }

    @Test
    fun `runtime context defaults keep product defaults`() {
        val ctx = ToolRuntimeContext(uiToolNames = UI_TOOLS)
        assertFalse("记忆默认关", ctx.memoryEnabled)
        assertFalse("后台虚拟屏实验开关默认关", ctx.backgroundVerifyOn)
        assertTrue("界面可用性未知按 true", ctx.uiUsable)
        assertFalse("计划模式默认否", ctx.modePlan)
        assertFalse("子代理档位默认不允许", ctx.subagentLevelAllowed)
        assertEquals("记忆工具集合默认与 ToolRegistry 同源", ToolRegistry.MEMORY_TOOLS, ctx.memoryToolNames)
        assertNull("默认不含权益判定", ctx.featureVerdict("reverse_workbench"))
        // 默认上下文 = 生产最保守形态：未启用任何扩展组、界面可用、开关按产品默认关
        assertTrue(ToolAdmission.resolveExposure("run_shell", ctx) is ToolVisibility.Visible)
        assertTrue(ToolAdmission.resolveExposure("apk_analyze", ctx) is ToolVisibility.Hidden)
        assertTrue(ToolAdmission.resolveExposure("remember_preference", ctx) is ToolVisibility.Hidden)
    }
}
