package com.mobileagent.tools.pipeline

import com.mobileagent.agent.ModePolicy
import com.mobileagent.tools.AgentRunLevelHolder
import com.mobileagent.tools.ToolCatalog
import com.mobileagent.tools.ToolExposure
import com.mobileagent.tools.ToolRegistry

/**
 * 工具条件准入（P1.1 工具流水线第一步 · 2026-11-07）：统一回答
 * 「这个工具在当前运行时上下文里，**能不能暴露给模型**、**能不能被执行**」。
 *
 * ## 为什么要有它
 *
 * 现在"工具准入"散在四处，每加一个工具都要记得全部改一遍：
 * - [ToolRegistry.defs]（L351-360）：`ToolExposure.isVisible(...) && ToolCatalog.isExposed(...)` 决定每步 schema；
 * - [ToolRegistry.execute]（L442-504）：计划模式 [ModePolicy]、子代理档位/会员、权益 `featureOf` 决定能否执行；
 * - [ToolRegistry.executeUnchecked]（L519-524）：记忆开关再硬拒一道；
 * - `AgentLoop`（L451-467）：档位/领域再裁一次。
 *
 * 判断链分散的代价：漏一处就出现"单测全绿、生产没接线"，或者"schema 里藏了、执行时还能跑"
 * 的语义分裂。这里把**准入**收成单一入口：调用方只问 `resolve(name, ctx)`，同时拿到两个独立结论。
 *
 * ## 硬约束（本类刻意保持纯逻辑）
 *
 * - **不碰 Android Context / 不联网 / 不读盘**：所有运行时事实由 [ToolRuntimeContext] 传入；
 * - **不重写既有规则**：暴露直接调 [ToolExposure] / [ToolCatalog]，计划模式直接调 [ModePolicy]，
 *   子代理/会员只接收布尔（来自 [AgentRunLevelHolder] / `EntitlementRepository`，刷新与缓存留在调用方）；
 * - **与现有行为严格等价**：`ToolAdmissionTest` 用矩阵逐项对比"旧判定组合结果 == 新 resolver 结果"，
 *   任何一条判定线被删/改了，测试都会红。
 *
 * ## 暴露 ≠ 执行（两个视角，别混成一个布尔）
 *
 * 现状里两者条件不同，必须分开建模：
 * - **计划模式**：工具仍在 schema 里（[ToolExposure]/[ToolCatalog] 不感知模式），执行时被 [ModePolicy] 拒；
 * - **隐藏 ≠ 禁用**：扩展组没启用 / 后台虚拟屏开关关 → 不进 schema；但模型按名硬调时
 *   [ToolRegistry.execute] 不检查暴露（由工具自身或其它闸门处理）；
 * - **记忆开关**：既不进 schema，也硬拒（ToolRegistry 注释："关着时连工具都不给模型"）；
 * - **权益软锁**：不隐藏（客户端软锁 fail-open），只在 [HARD_BLOCK_REASONS] 时拒绝执行。
 *
 * ## 接线现状（2026-11-07 已接入生产）
 *
 * - `ToolRegistry.defs()` → [resolveExposure]（每步热路径；只算暴露，不触发权益判定/任何副作用）；
 * - `ToolRegistry.execute()` → [resolveDispatch]（唯一执行收口；首个 Denied 直接回模型）；
 *   **调用方保留副作用**：子代理会员/权益快照的"补刷一次"、`noteConsumedLocal` 仍在 ToolRegistry 里做
 *   （S11：副作用留在边界层，本类只消费最终事实）；
 * - `ToolArgsValidator.validate(tool, argumentsJson)` 在同一收口、准入之后执行（参数预检）。
 *
 * 接线守卫见 `ToolPipelineWiringTest`（删掉任何一处接线都会红）。
 */
object ToolAdmission {

    /**
     * 记忆类工具（关闭记忆开关时"不出现在工具表 + 硬调也拒绝"，见 ToolRegistry.MEMORY_TOOLS）。
     *
     * 单一来源仍是 [ToolRegistry]：分类常量暂时留在旧中心层，等 Lead 完成 P1.1 接线后如需迁移再统一搬，
     * 这里不复制一份（复制就会漂移，本仓库有过"两处表达式各写一份"的事故）。
     */
    val MEMORY_TOOL_NAMES: Set<String> get() = ToolRegistry.MEMORY_TOOLS

    /** 子代理/草稿落盘（专家档 + 会员双硬门禁，见 ToolRegistry.SUBAGENT_ONLY_TOOLS）。 */
    val SUBAGENT_ONLY_TOOLS: Set<String> get() = ToolRegistry.SUBAGENT_ONLY_TOOLS

    /**
     * 权益判定里算"**明确**没授权"的原因（与 [ToolRegistry.execute] 现行 `hardBlockReasons` 逐字一致）。
     *
     * 只有这些才拒绝；`offline` / `stale` / `unauthenticated` 等属于软锁，一律 fail-open
     * （2026-10-27 用户反馈："断网/没登录就什么都不让用，我这手机 agent 就残废了"）。
     */
    val HARD_BLOCK_REASONS: Set<String> = setOf(
        "plan_required",
        "quota_exceeded",
        "disabled",
        "revoked",
        "expired",
    )

    /**
     * 记忆开关关闭时，模型硬调记忆类工具的拒绝文案。
     *
     * 与 [ToolRegistry.executeUnchecked] 现行文案**逐字一致**（用户可读中文，别新编词）。
     */
    const val MEMORY_DISABLED_MESSAGE: String =
        "记忆功能当前是关闭的（设置 → 记忆）。已跳过，没有记录任何内容。"

    /**
     * 已是会员、但本地会员授权快照过期（长任务里 TTL 到点）时，子代理被拦的文案。
     *
     * 2026-11-07 用户拍板：除云同步外全部免费 —— 子代理会员门禁已删除，只剩档位门禁；
 * 收费只剩云同步（不走工具层）。
     */
    const val SUBAGENT_MEMBERSHIP_STALE_MESSAGE: String =
        "子代理需要先在线校验会员授权（长任务里授权快照会过期）。请检查网络后重试，或到「我的」下拉刷新会员状态。"

    /**
     * 解析某工具在当前上下文下的准入结论（暴露 + 执行两个视角）。
     *
     * @param name 工具名（内置工具；`mcp__*` 等动态工具天然不在计划模式白名单里，会被 fail-closed 拒绝）
     * @param ctx 运行时事实（由调用方填好，本类不做 IO）
     */
    fun resolve(name: String, ctx: ToolRuntimeContext): ToolAdmissionResult =
        ToolAdmissionResult(
            visibility = resolveExposure(name, ctx),
            dispatch = resolveDispatch(name, ctx),
        )

    /**
     * 只算**暴露视角**（`defs()` 的 schema 过滤链用）。
     *
     * 有意不触发 [ToolRuntimeContext.featureVerdict]：权益判定可能带副作用/后续要联网刷新，
     * 不能每步给上百个工具组装 schema 时顺带跑一遍。
     */
    fun resolveExposure(name: String, ctx: ToolRuntimeContext): ToolVisibility {
        // 直接复用 ToolExposure / ToolCatalog 的真实函数：判定口径只有一套，本类不重写条件。
        val visible = ToolExposure.isVisible(
            name = name,
            uiToolNames = ctx.uiToolNames,
            uiUsable = ctx.uiUsable,
            memoryTools = ctx.memoryToolNames,
            memoryOn = ctx.memoryEnabled,
            backgroundVerifyOn = ctx.backgroundVerifyOn,
        )
        if (!visible) return ToolVisibility.Hidden(hiddenReasonOf(name, ctx))
        if (!ToolCatalog.isExposed(name, ctx.enabledGroups)) {
            return ToolVisibility.Hidden(ToolHiddenReason.GROUP_NOT_ENABLED)
        }
        return ToolVisibility.Visible
    }

    /**
     * 只算**执行视角**（`execute()` 的唯一收口用）。返回 [ToolDispatchDecision.Denied] 时，
     * 调用方直接 `return ToolResult.error(denied.message)`，不要执行工具。
     *
     * 判定顺序与 [ToolRegistry.execute] 现行的收口顺序一致（顺序本身是行为的一部分：
     * 同时命中多个门禁时，模型/用户看到的是**第一个**原因）：
     * 计划模式 → 子代理档位 → 子代理会员 → 权益 → 记忆开关。
     */
    fun resolveDispatch(name: String, ctx: ToolRuntimeContext): ToolDispatchDecision {
        // ① 计划模式（本轮未确认计划）：唯一执行收口处的硬门禁。判定复用 ModePolicy 的只读白名单
        //    （fail-closed：没分类的工具默认拒绝；run_shell 按命令内容静态判只读）。
        if (ctx.modePlan && !ctx.planConfirmed) {
            ModePolicy.planModeBlockedTool(name, ctx.argumentsJson)?.let {
                return ToolDispatchDecision.Denied(it)
            }
        }
        // ② 子代理：档位硬门禁（专家/自动升到专家才有）。判定来源 AgentRunLevelHolder，这里只收布尔。
        //    2026-11-07 用户拍板：子代理**不再收费**——会员判定已删；只剩"档位/域"这一能力边界。
        if (name in SUBAGENT_ONLY_TOOLS && !ctx.subagentLevelAllowed) {
            return ToolDispatchDecision.Denied(AgentRunLevelHolder.SUBAGENT_LOCKED_MESSAGE)
        }
        // ③ 商业化权益（声明式 ToolCatalog.featureOf）：2026-11-07 起所有工具功能点都免费（映射为空），
        //    保留这段逻辑只为未来"运营开关/灰度"复用；收费只剩云同步（不走工具层）。
        val feature = ToolCatalog.featureOf(name)
        if (feature != null) {
            val verdict = ctx.featureVerdict(feature)
            if (verdict != null && !verdict.ok && verdict.reason in HARD_BLOCK_REASONS) {
                // 文案格式与 ToolRegistry.execute 一致："[需要授权] <userMessage>（<reason>）"。
                // userMessage 由调用方用 verdict.userMessage(featureLabel) 渲染好（文案单源在权益层）。
                return ToolDispatchDecision.Denied(
                    "[需要授权] " + verdict.userMessage + "（" + verdict.reason + "）",
                )
            }
        }
        // ⑤ 记忆开关：暴露层已隐藏，这里防模型凭上下文记忆硬调（顺序与现行 executeUnchecked 一致：
        //    在权益门禁之后、风险闸门之前）。
        if (name in ctx.memoryToolNames && !ctx.memoryEnabled) {
            return ToolDispatchDecision.Denied(MEMORY_DISABLED_MESSAGE)
        }
        return ToolDispatchDecision.Admitted
    }

    /**
     * 暴露视角的"为什么没暴露"（仅诊断/日志用，不参与判定）。
     *
     * 判定本身完全委托 [ToolExposure.isVisible]；这里只按它**同样的顺序**给原因打标签，
     * 所以两者不会因为条件顺序不同而漂移。若以后 ToolExposure 新增隐藏条件，这里会落到
     * [ToolHiddenReason.GROUP_NOT_ENABLED] 这个默认分支——需要同步看一眼。
     */
    private fun hiddenReasonOf(name: String, ctx: ToolRuntimeContext): ToolHiddenReason = when {
        name in ctx.memoryToolNames -> ToolHiddenReason.MEMORY_OFF
        name in ToolExposure.BACKGROUND_VERIFY_TOOLS -> ToolHiddenReason.BACKGROUND_VERIFY_OFF
        name in ctx.uiToolNames -> ToolHiddenReason.UI_CHANNEL_UNAVAILABLE
        else -> ToolHiddenReason.GROUP_NOT_ENABLED
    }
}

/**
 * 运行时事实（**纯数据**）：准入判定需要的一切都由调用方填好。
 *
 * 为什么不用"读全局"：本类要被单测矩阵逐项对比旧行为，事实必须显式传入（S11：不靠时序/全局态承载正确性）。
 *
 * @param uiToolNames 界面工具名集合（生产 = `ToolRegistry` 的 `uiMap.keys`）。**必传**：
 *   界面通道不可用时要靠它把这些工具藏掉，用空集合会让"隐藏"静默失效。
 * @param modePlan 本轮是否是计划模式（`RunModeHolder.get(conversationId) == ChatMode.PLAN`）。
 * @param planConfirmed 计划模式下本轮是否已确认计划（`RunModeHolder.planConfirmed`）。
 * @param memoryEnabled 「记忆」开关（`SettingsRepository.memoryEnabled`，产品默认关）。
 * @param backgroundVerifyOn 「后台虚拟屏验收」实验开关（`SettingsRepository.backgroundAppVerify`，产品默认关）。
 * @param uiUsable 界面通道是否大概率可用（`UiTools.availableForModel()`；未知按 true）。
 * @param enabledGroups 本轮 `use_tools` 启用的扩展组（`ToolScopeState.groups`）。
 * @param subagentLevelAllowed 实际档位是否允许子代理（`AgentRunLevelHolder.subagentAllowed`）。
 * @param subagentEntitled 会员权益是否允许子代理（`EntitlementRepository.canUseSubagentTools()`，调用方已补刷）。
 * @param isMember 是否已是会员（只用于区分"授权快照过期"与"未开通"文案）。
 * @param argumentsJson 本次调用参数 JSON（`run_shell` 计划模式只读判定需要；没有参数就 `"{}"`）。
 * @param memoryToolNames 记忆类工具名（默认 [ToolAdmission.MEMORY_TOOL_NAMES]，与 ToolRegistry.MEMORY_TOOLS 同源）。
 * @param featureVerdict 权益判定：feature → 判定；`null` = 不拦（无功能点/无快照/离线/软锁）。
 *   由调用方从 `EntitlementRepository.check()` 结果映射，**不得**在这里做网络/刷新/核销等副作用。
 */
data class ToolRuntimeContext(
    val uiToolNames: Set<String>,
    val modePlan: Boolean = false,
    val planConfirmed: Boolean = false,
    val memoryEnabled: Boolean = false,
    val backgroundVerifyOn: Boolean = false,
    val uiUsable: Boolean = true,
    val enabledGroups: Set<String> = emptySet(),
    val subagentLevelAllowed: Boolean = false,
    val subagentEntitled: Boolean = false,
    val isMember: Boolean = false,
    val argumentsJson: String = "{}",
    val memoryToolNames: Set<String> = ToolAdmission.MEMORY_TOOL_NAMES,
    val featureVerdict: (String) -> ToolFeatureVerdict? = { null },
)

/**
 * 权益判定的最小事实集（由调用方从 `EntitlementRepository.Verdict` 映射）。
 *
 * @param ok 是否已授权
 * @param reason 未授权原因（如 `plan_required` / `offline` / `stale`）；只有
 *   [ToolAdmission.HARD_BLOCK_REASONS] 里的原因会拦截。
 * @param userMessage **已渲染好**的用户可读文案，必须是
 *   `verdict.userMessage(ToolCatalog.featureLabel(feature))` 的结果（文案单源仍在权益层）。
 */
data class ToolFeatureVerdict(
    val ok: Boolean,
    val reason: String = "",
    val userMessage: String = "",
)

/** 暴露视角结论（与执行视角独立：[ToolVisibility.Hidden] 不代表执行一定被拒——隐藏 ≠ 禁用）。 */
sealed interface ToolVisibility {
    /** 出现在本步工具 schema 列表里。 */
    data object Visible : ToolVisibility

    /** 不进 schema；[reason] 仅用于诊断/日志。 */
    data class Hidden(val reason: ToolHiddenReason) : ToolVisibility
}

/** 执行视角结论。 */
sealed interface ToolDispatchDecision {
    /** 放行，可真正执行。 */
    data object Admitted : ToolDispatchDecision

    /** 拒绝；[message] 是可直接回给模型/用户的可读中文（沿用现有文案）。 */
    data class Denied(val message: String) : ToolDispatchDecision
}

/** 隐藏原因（诊断用，不面向用户）。 */
enum class ToolHiddenReason {
    /** 记忆开关关闭；记忆类工具整轮不暴露（省 schema，也不在描述里暗示"记下来"）。 */
    MEMORY_OFF,

    /** 「后台虚拟屏验收」实验开关关闭；backdisplay_open / backdisplay_screenshot 不暴露。 */
    BACKGROUND_VERIFY_OFF,

    /** 界面通道不可用（无障碍/root/Shizuku 全不可用），界面工具不暴露。 */
    UI_CHANNEL_UNAVAILABLE,

    /** 扩展组未启用（或工具不在核心/常驻集合里）。 */
    GROUP_NOT_ENABLED,
}

/** [ToolAdmission.resolve] 的结果：两个视角独立表达，别压成一个布尔。 */
data class ToolAdmissionResult(
    /** 暴露视角：能不能出现在本步工具 schema 列表。 */
    val visibility: ToolVisibility,
    /** 执行视角：能不能真正执行。 */
    val dispatch: ToolDispatchDecision,
) {
    /** 便捷投影：是否暴露（`defs()` 过滤用）。 */
    val expose: Boolean get() = visibility is ToolVisibility.Visible

    /** 便捷投影：为什么没暴露（仅诊断）。 */
    val hiddenReason: ToolHiddenReason? get() = (visibility as? ToolVisibility.Hidden)?.reason

    /** 便捷投影：是否放行执行。 */
    val admitted: Boolean get() = dispatch is ToolDispatchDecision.Admitted

    /** 便捷投影：拒绝文案；放行时为 null（`execute()` 收口直接回给模型）。 */
    val denialMessage: String? get() = (dispatch as? ToolDispatchDecision.Denied)?.message
}
