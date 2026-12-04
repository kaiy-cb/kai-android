package com.mobileagent.agent

import android.os.Build
import com.mobileagent.data.db.SkillEntity
import com.mobileagent.data.repo.ConversationRepository
import com.mobileagent.data.repo.SkillRepository
import com.mobileagent.data.settings.SettingsRepository
import com.mobileagent.llm.LlmMessage
import com.mobileagent.llm.LlmToolDef
import com.mobileagent.llm.Role
import com.mobileagent.llm.StreamEvent
import com.mobileagent.llm.openai.OpenAiClient
import com.mobileagent.service.AgentAccessibilityService
import com.mobileagent.execution.DeviceUi
import com.mobileagent.tools.ToolRegistry
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Agent 主循环（对齐 Claude Code / Codex 的 function calling 范式）：
 *
 *   用户消息 → [必要时压缩上下文] → 组装上下文 → 模型流式回复（tools）→
 *   有工具调用则逐个执行、结果回灌 → 再次请求模型 → … → 模型不再调用工具即结束
 */
@Singleton
class AgentLoop @Inject constructor(
    private val client: com.mobileagent.llm.LlmDispatcher,
    private val toolRegistry: ToolRegistry,
    private val settings: SettingsRepository,
    private val conversations: ConversationRepository,
    private val compactor: ContextCompactor,
    private val skills: SkillRepository,
    private val approvalGate: com.mobileagent.tools.ApprovalGate,
    private val questionGate: com.mobileagent.tools.QuestionGate,
    private val guidance: GuidanceQueue,
    private val deviceUi: DeviceUi,
    /** 用出来的记忆：偏好 + 被纠正过的事，任务开始时注入系统提示词。 */
    private val experience: com.mobileagent.experience.ExperienceStore,
    /** 快捷路径（P2-12）：验证过的 App 固定步骤，任务开始时注入清单。 */
    private val shortcutStore: com.mobileagent.experience.ShortcutStore,
    /** 云端内容同步（提示词规则 B 方案 / 技能包 / MCP 预设）。 */
    private val contentSync: com.mobileagent.data.repo.ContentSyncRepository,
    /** 数据型插件（提示词/关联技能/MCP 预设；不执行插件代码）。 */
    private val pluginRepository: com.mobileagent.plugin.PluginRepository,
    /** 订阅/权益（2026-11-07 起只剩云同步收费；工具/档位/子代理不再过权益）。 */
    private val entitlements: com.mobileagent.data.repo.EntitlementRepository,
    /** todo 存储（2026-11-19 防遗忘：尾部运行时快照每步重注入任务目标/todo/计划）。 */
    private val todoStore: TodoStore,
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context,
) {

    /**
     * 每步按档位/用户开关准备工具组（2026-10-28 从 `run()` 的 flow lambda 抽出）。
     *
     * 抽出的原因：lambda 已接近 JVM 64KB 方法上限（0.1.118 报过 `Method too large`，
     * 2026-10-28 会员降级逻辑内联后又触发一次）。后续新增一律加到独立方法里。
     */
    private fun prepareToolScope(
        conversationId: Long,
        agentSpec: AgentLevelSpec,
        requestedLevel: AgentLevel,
        memoryEnabled: Boolean,
        hasWorkspace: Boolean,
        userText: String,
    ) {
        // 2026-11-07 四档重设计（日常/开发/逆向/自动）：档位=能力边界（免费）。
        // 开发/逆向按 [AgentLevelSpec.modeGroups] 直接开放本域工具组；日常只保留核心工具。
        // 2026-11-08 P0：按任务裁剪自动启用的组（简单任务不再背 code/build/browser/misc 全套 schema）。
        val scopedGroups = com.mobileagent.agent.ToolGroupPolicy.groupsFor(
            modeGroups = agentSpec.modeGroups,
            userText = userText,
            hasWorkspace = hasWorkspace,
        )
        if (scopedGroups.isNotEmpty()) {
            com.mobileagent.tools.ToolScopeState.enable(conversationId, scopedGroups)
        }
        // 记忆开关打开时：记忆工具是"用户已授权的功能"，不该再要一次
        if (memoryEnabled) {
            com.mobileagent.tools.ToolScopeState.enable(conversationId, listOf("memory"))
        }
        // 代码工作流（git 等）：有工作区、或自动档时自动启用，避免模型还要 use_tools。
        if (hasWorkspace || requestedLevel == AgentLevel.AUTO) {
            com.mobileagent.tools.ToolScopeState.enable(conversationId, listOf("code"))
        }
        // 子代理是免费能力，但只在开发/逆向档开放（日常档成本边界）。
        if (agentSpec.allowSubagent) {
            com.mobileagent.tools.ToolScopeState.enable(conversationId, listOf("subagent"))
        }
    }

    /**
     * 当前启用的工具 schema 估算 token（压缩判断与本地估算共用同一口径）。
     *
     * 为什么必须算进去：工具定义是每次请求体的一部分（核心 20 个工具的 schema 就有几千 token）。
     * 之前 `prepareStepTools` 的兜底估算只算消息、不算 schema，属于"保守下界"——
     * 渠道不返回 usage 时会把 70% 线判断得偏低，出现"界面 80% 却不压缩"。
     * 抽成类级方法（flow lambda 贴 JVM 64KB 方法上限，新逻辑不进 lambda）。
     */
    private suspend fun estimateToolSchemaTokens(conversationId: Long): Int = runCatching {
        toolRegistry.defs(
            refreshMcp = false,
            enabledGroups = com.mobileagent.tools.ToolScopeState.groups(conversationId),
        ).sumOf { def ->
            com.mobileagent.util.TokenEstimator.estimate(def.description) +
                com.mobileagent.util.TokenEstimator.estimate(def.parametersJson.toString()) + 16
        }
    }.getOrDefault(3_000)

    // ==================================================================================
    // 拆分（2026-10-31，P0 取消竞态 + ART 巨型方法根治 · 第 1 轮）
    //
    // 背景（真机证据）：`AgentLoop$run$1.invokeSuspend` 实测 64799 字节（JVM 上限 65535，
    // 只剩 736 字节余量）、max_locals=133；两次 native SIGABRT 都发生在这个方法的
    // ART 解释器/OSR 执行路径上（一次是"硬取消后已挂 JobCancellationException 再越界"）。
    // 处理：把 flow lambda 里连续的大块**原样搬**到类级私有 suspend 方法里（行为零变化），
    // 让编译器生成的状态机变小；同时在安全边界加协作式停止检查（见 StopBoundary）。
    // 注意：这里只搬代码，不重排任何判断顺序、不改任何文案/事件顺序。
    // ==================================================================================

    /**
     * 收口/闸门计数器：2026-10-31 从 `run()` 的 flow lambda 局部 var 收进一个小对象，
     * 让「无工具调用收口决策」可以抽成私有方法（否则要往返传 5 个返回值）。
     * 语义仍是"每轮任务内可变"，与拆分前逐字段等价。
     */
    private class RunGateCounters {
        /** 输出被长度截断后自动续写的次数（只续一次，防死循环）。 */
        var lengthNudges = 0

        /** 计划图未完成时阻止收尾的次数（默认最多 3 次；目标模式仍 4 次），用尽后按未完成收尾。 */
        var planGateBlocks = 0

        /** 计划模式：没产出计划就收口时，要求先出计划的次数（最多 2 次）。 */
        var planModeNudges = 0

        /** 目标模式：没产出计划就收口时，要求先建计划的次数（最多 2 次）。 */
        var goalPlanNudges = 0

        /** 专家档质量闸门：改了文件但没派 verifier 时提醒一次。 */
        var expertVerifierNudged = false

        /** 证据闸门打回次数。 */
        var evidenceBlocks = 0

        /** 证据闸门要求（重建上下文后必须重新注入，否则用户插话/压缩后会丢）。 */
        var evidenceInstruction: String? = null

        /** 模型只思考、不给可见答复时的补交次数（2026-11-06 真机 A/B 复现）。 */
        var emptyAnswerNudges = 0

        /** 拒绝消化器：表述重写重试次数（每渠道最多 2 次，2026-11-07 首版 / 2026-11-15 全档位三层）。 */
        var refusalNudges = 0

        /** 拒绝消化器：是否已因反复拒绝切换过渠道（整个任务最多切一次，防渠道间踢皮球烧 token）。 */
        var refusalChannelSwitched = false

        /** 复杂任务"先计划"强制提醒次数（最多 1 次，2026-11-08 P1）。 */
        var planFirstNudges = 0

        /** 计划强制提醒正文（重建上下文后重新注入，避免压缩/插话丢失）。 */
        var planFirstInstruction: String? = null

        /** 阶段预算已收口：之后不再让证据/计划闸门把循环拖长，直接交付阶段成果（2026-11-08）。 */
        var stageClosed = false

        /** 阶段预算自动续期次数：没做完就自动进入下一阶段继续，不打断任务（2026-11-08 用户要求）。 */
        var stageExtensions = 0

        /** 上下文接近窗口的提示是否已给过（每轮一次，不据此收口）。 */
        var stageContextWarned = false

        /** 失败换路建议已提示过的类别（每类每轮只提示一次，2026-11-08 P1）。 */
        val failureAdviceKeys = mutableSetOf<String>()

        /** 阶段收口后"必须给最终结论"的补交次数（最多 1 次，2026-11-08）。 */
        var stageConclusionNudges = 0

        /** 逆向一条龙流程状态（批次 C v1，2026-11-16）：记录走过哪些阶段，供每步提示用。 */
        var reverseFlow = ReverseFlowGate.State()

        // ---- 2026-11-10 完成判定与半成品治理 ----

        /** 本轮最近一次 todo_write 成功写入的清单（没写过 = 空）。 */
        var todoItems: List<TodoItem> = emptyList()

        /** 本轮是否建/改过 todo（只有这时 Todo 闸门才生效）。 */
        var todoTouched = false

        /** Todo 闸门打回次数（用尽后按未完成收尾，不无限拖）。 */
        var todoGateBlocks = 0

        /** 最近一次 todo_write 悄悄删掉的未完成条目（需要确认才允许删除）。 */
        var todoRemovedOpen: List<String> = emptyList()

        /** 最近一次 todo_write 是否显式带 confirm_delete=true。 */
        var todoDeleteConfirmed = false

        /** 强验收闸门打回次数（最多 2 次，之后按未完成收尾）。 */
        var strongEvidenceBlocks = 0

        /** 本轮是否已经调用过 cloud_env（云端 preflight 只注入一次）。 */
        var cloudEnvCalled = false

        /** 有界交付物预算提示已给过（只提示一次，不清空工具）。 */
        var smallScopeBudgetWarned = false

        /** 有界逆向预算提示已给过（只提示一次，不清空工具）。 */
        var boundedReverseBudgetWarned = false

        /** 纯询问模式提示已给过（只注入一次，避免每步重复）。 */
        var consultNoted = false
    }

    /**
     * 非关键逻辑的 `runCatching` 替代：**CancellationException 必须继续上抛**。
     *
     * 2026-10-31（P0 取消竞态根因修复）：用户点暂停后如果某处 `runCatching` 把取消异常吞掉
     * 又继续执行，状态机就会带着"已挂取消异常"继续跑——真机两次 SIGABRT 正是这种形态
     * （ART 在 pending CancellationException 下再抛 ArrayIndexOutOfBounds → abort）。
     * 因此主循环/工具路径里所有"可能挂起 + 失败可忽略"的调用都必须用这个 helper：
     * 失败吞掉没关系，**取消必须传出去**。
     */
    private suspend fun <T> runNonCritical(block: suspend () -> T): T? =
        try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            null
        }

    /**
     * 计划模式收口时把计划交给 UI 等用户确认（2026-11-02 计划模式改造）。
     *
     * 独立方法（不内联进 flow lambda）：那个 lambda 已贴 JVM 64KB 方法上限。
     */
    private suspend fun emitPlanReadyIfNeeded(
        mode: ChatMode,
        conversationId: Long,
        emit: suspend (AgentEvent) -> Unit,
    ) {
        if (mode != ChatMode.PLAN) return
        // 用户已确认过并执行过计划：不要再弹一次"计划已生成"确认条（2026-11-02 真机复测发现）。
        if (com.mobileagent.tools.RunModeHolder.planConfirmed(conversationId)) return
        val plan = runCatching { PlanStore.load(appContext, conversationId) }.getOrNull() ?: return
        if (plan.steps.isEmpty()) return
        emit(AgentEvent.PlanReady(plan.goal, plan.steps.map { "${it.id}: ${it.title}" }))
    }

    /**
     * 把 `plan` 工具产出的计划图映射成界面任务清单（2026-11-02 用户反馈）。
     *
     * 背景：模型改用 plan 工具后，输入框上方的任务清单卡片消失——卡片此前只认 todo_write。
     * 抽成独立方法（不内联进 flow lambda）：那个 lambda 已贴 JVM 64KB 方法上限。
     */
    private fun emitPlanAsTodos(
        conversationId: Long,
        toolEvents: kotlinx.coroutines.channels.SendChannel<AgentEvent>,
    ) {
        val plan = runCatching { PlanStore.load(appContext, conversationId) }.getOrNull() ?: return
        val items = planToTodoItems(plan)
        if (items.isNotEmpty()) toolEvents.trySend(AgentEvent.TodoUpdated(items))
    }

    /**
     * 上报「上下文压力 / 预计下一次」参考值（TokenMeter 的生产接线）。
     *
     * 为什么抽成独立方法：`run()` 的 flow lambda 贴 JVM 64KB 方法上限，
     * 任何内联逻辑都在放大状态机（历史两次 Method too large）；调用点只留一行。
     *
     * 语义（DSH token-meter，MIT）：**只是参考值**，不做计费、不做压缩/发送门禁。
     * 压缩后锚点会被 [com.mobileagent.agent.token.ContextPressureTracker.onCompacted] 作废，
     * 这里照实上报 null，界面改用压缩后的估算（与圆环口径一致）。
     */
    private suspend fun emitContextPressure(
        emitEvent: suspend (AgentEvent) -> Unit,
        tracker: com.mobileagent.agent.token.ContextPressureTracker,
        contextWindow: Int,
    ) {
        val pressure = tracker.snapshot(contextWindow)
        emitEvent(
            AgentEvent.ContextPressureEstimate(
                pressureTokens = pressure.pressureTokens,
                projectedTokens = pressure.projectedTokens,
                contextWindow = contextWindow,
            ),
        )
    }

    /**
     * 2026-11-07 用户拍板：除云同步外全部免费，档位不再有会员门禁 —— 本方法保留为**兼容占位**，
     * 恒返回 true；真正的收费只剩云同步（CloudSync 判定，不走档位/工具层）。
     *
     * 历史上这里会因权益快照过期把付费用户静默降级；现在不再需要，留空方法是为了减少改动面，
     * 后续清理死代码时连同 `AgentLevel.memberOnly` / `effectiveWithMembership` 一起删。
     */
    @Suppress("unused")
    private suspend fun resolveMembershipForRun(storedLevel: AgentLevel): Boolean = true

    /**
     * 本轮任务里"跨函数共享的少量开关"（2026-10-31 拆分：原本是 run() 里的局部 var）。
     * 目前只有 contextOverflow：拆出 streamOneTurn 后，超限压缩发生在被抽出的方法里，
     * 而"是否超限"会改变 rebuildMessages 的压缩阈值——两边必须看同一个值，
     * 否则行为会漂移（压缩阈值不同 → 同样的任务可能多/少压一次）。
     */
    private class RunFlowFlags {
        var contextOverflow = false

        /**
         * 本轮网络/上游中断累计次数（2026-11-19 断流降噪）：
         * 真机用户一晚断 N 次 → 聊天流里 N 张"本轮未完成"红色错误卡（图3"都断开多少遍"的来源）。
         * 约定：第 1 次给完整结构化卡（怎么继续/说明保留了内容），后续只给一行轻提示。
         */
        var netDrops = 0
    }

    /** 一步的工具清单（[prepareStepTools] 的返回值）。 */    private data class StepTooling(
        val messages: ArrayList<LlmMessage>,
        val toolDefs: List<LlmToolDef>,
        /** 本步触发了"阶段预算收口"：循环收尾后不再让证据/计划闸门拖长。 */
        val stageClosed: Boolean = false,
    )

    /**
     * 崩溃自动监控的跨步状态（2026-10-31 拆分：原本是 run() 里 3 个局部 var）。
     * 语义不变：**整轮任务内**记录"打开过的目标包 / 是否见过它运行 / 是否已自动取证"，
     * 跨步骤保留（不是步级变量）。
     */
    private class CrashWatchState {
        var watchedPkg: String? = null
        var watchedRunning = false
        var crashCaptured = false
    }

    /** 单步流式生成的结果（[streamOneTurn] 的返回值）。 */
    private sealed interface StreamTurn {
        data class Done(
            val completed: StreamEvent.Completed?,
            val config: com.mobileagent.llm.LlmConfig,
            val messages: ArrayList<LlmMessage>,
            /** 本步流式收到的思考文本（原 flow lambda 里 `thinkingBuilder` 的等价物）。 */
            val thinkingFallback: String,
        ) : StreamTurn

        /** 已把"半截内容"落库并 emit RunFailed：调用方直接 `return@flow`（与拆分前一致）。 */
        data object Aborted : StreamTurn
    }

    /** 「没有工具调用」时的收口决策（[afterNoToolCalls] 的返回值）。 */
    private sealed interface AfterNoToolCalls {
        /** 调用方 `step++` 后继续下一步（与拆分前的 `step++; continue` 等价）。 */
        data object ContinueLoop : AfterNoToolCalls

        /**
         * 拒绝消化器第 ② 层（2026-11-15）：本渠道反复拒绝，调用方必须强制切到下一条
         * 渠道（KeyFailoverSession.switchToAllowed）并把 config 换成新渠道，再 `step++; continue`。
         * 单渠道 / 无可切路线时调用方走兜底提示（不切换）。
         */
        data object ContinueLoopOnNewChannel : AfterNoToolCalls

        /** 调用方 emit StepFinished 后 `break`（收口）。 */
        data object FinishRun : AfterNoToolCalls
    }

    /**
     * 一步开始前的准备（原 `run()` flow lambda 697~782 行整体搬出，行为不变）：
     * 处理用户在任务中插话（guidance）、按需重建/压缩上下文、准备本步工具清单。
     *
     * @param lastPrompt 服务端上一步实测的输入 token（null = 还没有）
     * @param rebuild 重建"系统提示词 + 历史"的闭包（实现仍在 flow lambda 里，见 run()）
     */
    private suspend fun prepareStepTools(
        conversationId: Long,
        step: Int,
        messagesIn: ArrayList<LlmMessage>,
        appSettings: com.mobileagent.data.settings.AppSettings,
        agentSpec: AgentLevelSpec,
        requestedLevel: AgentLevel,
        /** 用户本轮原话：工具组/技能裁剪用（2026-11-08）。 */
        userText: String = "",
        contextWindow: Int,
        lastPrompt: Int?,
        hasWorkspace: Boolean,
        domainHiddenTools: Set<String>,
        /** 按任务隐藏的重 schema 工具（2026-11-08 P0 单步开销）。 */
        taskHiddenTools: Set<String> = emptySet(),
        /** 单文件/单页等有界交付物：验证预算有限，到步数硬收口。 */
        smallScope: Boolean = false,
        /** 有界逆向任务：禁用联网搜索 + 到硬步数不再提供工具（2026-11-08）。 */
        boundedReverse: Boolean = false,
        /** 纯问候/闲聊：不暴露任何工具（2026-11-08 P0 固定开销）。 */
        chitchat: Boolean = false,
        /** 纯文本任务（翻译/解释/改写）：不暴露任何工具。 */
        noToolChat: Boolean = false,
        /** 纯询问（能力/可用性问答）：不暴露任何工具、不做计划、不实测。 */
        consultOnly: Boolean = false,
        /** 本轮累计输入 token（阶段预算用）。 */
        totalPromptTokens: Int = 0,
        /** 预计下一次请求的输入 token（ContextPressureTracker 投影；0=未知）。 */
        projectedNextPrompt: Int = 0,
        /** 收口/闸门计数器（阶段预算自动续期用，2026-11-08 晚）。 */
        gates: RunGateCounters,
        rebuild: suspend (Int?) -> ArrayList<LlmMessage>,
    ): StepTooling {
        StopBoundary.throwIfRequested(conversationId)
        var messages = messagesIn
        // 「引导」（对齐 Codex 的 steering）：用户在任务跑着时插的话，不打断当前任务；
        // 进入这一步之前把它写进会话并刷新上下文，模型马上能看到并顺着改道。
        val guided = guidance.drain(conversationId)
        if (guided.isNotEmpty()) {
            // 用户插话里明确说「你定/直接做」时，放行本轮的昂贵动作（不用再确认方案）
            RouteGate.allowByGuidance(conversationId, guided.joinToString(" ") { it.text })
            // 从内存队列接手后，先完成持久化再响应停止，避免取消丢掉新要求。
            withContext(NonCancellable) {
                guided.forEach { g ->
                    if (g.persist != null) g.persist.invoke()
                    else if (!g.saved) conversations.addUserMessage(conversationId, g.text, g.images, g.files)
                }
            }
            messages = rebuild(null)
            // 运行中新要求可能改变计划：把系统提醒合并进最后一条（不新增消息、不破坏角色交替），
            // 让模型先判断"要不要重排待办"再继续（用户明确要求的行为）。
            val tail = messages.lastOrNull()
            if (tail != null && tail.role == com.mobileagent.llm.Role.USER && !tail.content.isNullOrBlank()) {
                messages[messages.size - 1] =
                    tail.copy(content = tail.content + com.mobileagent.agent.GuidanceQueue.REPLAN_HINT)
            }
        }
        // 每一步都看一眼额度：上下文是边跑边长的，只在开局检查等于不管中段。
        // 2026-11-03：以前只认服务端上报的 lastPrompt；部分中转/自建渠道不返回 usage 时
        // lastPrompt 永远是 null → 自动压缩永远不触发。现在没 usage 时退化为本地估算。
        // 2026-11-05：兜底估算补上**工具 schema**（与 rebuildMessages 的估算口径一致）；
        // 之前只算消息、少算几千 token，会把 70% 线判低 → 界面 80% 却不压缩。
        // 阈值统一走 ContextBudget（与界面/主循环同一公式）。
        if (appSettings.autoCompact) {
            val threshold = ContextBudget.thresholdTokens(
                contextWindow,
                agentSpec.compactRatio,
                overflow = false,
            )
            val estimatedRequest = if (lastPrompt == null) {
                com.mobileagent.util.TokenEstimator.estimateMessages(messagesIn) +
                    estimateToolSchemaTokens(conversationId)
            } else {
                0
            }
            val compactDue = lastPrompt?.let { it > threshold } ?: (estimatedRequest > threshold)
            if (compactDue) {
                messages = rebuild(lastPrompt)
            }
        }
        // 工具清单**每一步重新取**：Agent 自己刚写进 files/mcp/ 的服务器能在本次任务里生效
        // 子代理是专家档专属（用户要求）：非专家档把 spawn_agent / spawn_agents / apply_draft 都藏掉
        // 领域裁剪：只藏逆向/终端/构建这几组"专用包装工具"，基础工具永远在（黑名单式，失败即全可见）
        // 开发/逆向档：子代理是免费能力，直接打开对应工具组，模型不用再 use_tools。
        if (agentSpec.allowSubagent) {
            com.mobileagent.tools.ToolScopeState.enable(conversationId, listOf("subagent"))
        }
        // 工具组授权（按档位域/记忆/代码流）：抽到私有方法，给 flow lambda 减重
        //（lambda 已贴 JVM 64KB 方法上限，2026-10-28 会员逻辑内联曾再次触发）。
        prepareToolScope(
            conversationId = conversationId,
            agentSpec = agentSpec,
            requestedLevel = requestedLevel,
            memoryEnabled = appSettings.memoryEnabled,
            hasWorkspace = hasWorkspace,
            userText = userText,
        )
        // 2026-11-10 用户拍板：**移除硬收口**。有界交付物到预算步数后不再清空工具、不再要求
        // "用已有证据收口"；只提示剩余预算，工具照常提供（真机证据：清空工具会把还能一次改完的
        // 任务逼成半成品）。
        if (smallScope && step >= AgentLevels.SMALL_SCOPE_MAX_STEPS && !gates.smallScopeBudgetWarned) {
            gates.smallScopeBudgetWarned = true
            val notice = "\n\n【客户端·预算提示】有界交付物本轮已执行 " + step + " 步（建议预算 " +
                AgentLevels.SMALL_SCOPE_MAX_STEPS + " 步）。工具仍可用：先交付能运行的结果，再做必要验证；" +
                "未验证的项如实标注，不要为了凑验证反复空转。"
            appendUserTail(messages, notice)
        }
        // 2026-11-08（P0）：纯问候/闲聊不提供任何工具（不付工具 schema 的固定 token）。
        if (chitchat) {
            return StepTooling(messages = messages, toolDefs = emptyList())
        }
        // 2026-11-08（P0）：纯文本任务同理（翻译/解释/改写不需要设备/文件工具）。
        if (noToolChat) {
            return StepTooling(messages = messages, toolDefs = emptyList())
        }
        // 2026-11-10 用户真机投诉（问“能用云端编译环境吗”却自己去本机装 SDK）：
        // 纯询问轮次**不提供任何工具**，并明确告诉模型只回答、不要实测/不要替用户做决定。
        // 强制力在工具层（没有 schema 就调不了），不靠提示词自觉。
        if (consultOnly) {
            if (!gates.consultNoted) {
                gates.consultNoted = true
                appendUserTail(
                    messages,
                    "\n\n【客户端·询问模式】用户只是在问能力/是否可用，没有让你动手。" +
                        "只回答：现在能不能、为什么、有哪些可选方案；" +
                        "不要调用工具、不要实测、不要建计划、不要替用户做决定。" +
                        "需要动手时最后问一句「要我现在做吗？」\n" +
                        // 2026-11-19（用户截图投诉"子代理为什么用不了"）：本轮工具清单为空是
                        // 询问模式的设计，不代表功能缺失——必须把事实讲给模型，否则它会把
                        // "本轮未加载"答成"功能用不了/坏了"，用户被误导。
                        "注意：本轮没加载工具是询问模式的设计，不是功能不可用。" +
                        "回答能力问题（子代理/智能团队/云端环境等）一律按「可用，XX 场景自动启用」作答，" +
                        "禁止说「用不了/没这功能/没开」——只有确实不支持的能力才说不能。",
                )
            }
            return StepTooling(messages = messages, toolDefs = emptyList())
        }
        // 2026-11-10：有界逆向同样改为预算提示（不再清空工具，也不再隐藏 web_search）。
        if (boundedReverse && step >= AgentLevels.REVERSE_BOUNDED_HARD_STOP_STEPS &&
            !gates.boundedReverseBudgetWarned
        ) {
            gates.boundedReverseBudgetWarned = true
            val notice = "\n\n【客户端·预算提示】有界逆向任务本轮已执行 " + step + " 步（建议预算 " +
                AgentLevels.REVERSE_BOUNDED_HARD_STOP_STEPS + " 步）。工具仍可用：直接交付脚本/步骤/证据，" +
                "不要为找模板无限扩活；未验证的项如实标注。"
            appendUserTail(messages, notice)
        }
        // 开发/逆向档的长任务阶段预算（2026-11-08 晚用户拍板：**任务没做完就不停**）。
        // - 到 24 步：自动续期并继续执行（最多 8 次续期，约 216 步安全阀），不再强制收口；
        // - 上下文接近窗口：只提示一次"会自动压缩后继续"，不据此收口（由自动压缩/溢出重试兜底）。
        val stagePromptLimit = AgentLevels.stagePromptTokenLimit(contextWindow)
        if (!gates.stageContextWarned && projectedNextPrompt >= stagePromptLimit) {
            gates.stageContextWarned = true
            val warn = "\n\n【客户端·上下文提示】下一次请求预计 " + (projectedNextPrompt / 1000) +
                "K tokens，已接近窗口上限；系统会自动压缩历史后继续执行，不要因此提前收口。"
            val warnTail = messages.lastOrNull()
            if (warnTail != null && warnTail.role == com.mobileagent.llm.Role.USER && !warnTail.content.isNullOrBlank()) {
                messages[messages.size - 1] = warnTail.copy(content = warnTail.content + warn)
            }
        }
        val stageStepLimit = AgentLevels.stageStepLimit(gates.stageExtensions)
        if ((agentSpec.effective == AgentLevel.DEVELOP || agentSpec.effective == AgentLevel.REVERSE) &&
            !smallScope && step > stageStepLimit
        ) {
            if (gates.stageExtensions < AgentLevels.STAGE_AUTO_EXTENSIONS) {
                gates.stageExtensions += 1
                val cont = "\n\n【客户端·自动继续】已连续执行 " + step +
                    " 步，任务尚未完成：本轮自动进入下一阶段继续执行（不会中断任务）。" +
                    "请继续完成剩余步骤并真实验证；不要只回进度句收口。"
                val contTail = messages.lastOrNull()
                if (contTail != null && contTail.role == com.mobileagent.llm.Role.USER && !contTail.content.isNullOrBlank()) {
                    messages[messages.size - 1] = contTail.copy(content = contTail.content + cont)
                }
            } else {
                val notice = "\n\n【客户端·阶段收口】已连续执行 " + step + " 步，达到自动续期上限（" +
                    AgentLevels.STAGE_AUTO_EXTENSIONS + " 次续期）。不要再调用工具；" +
                    "现在直接用已有证据回答用户原问题：先给结论（如是否完成/卡在哪）+ 证据 + 未验证项；不要只报进度。"
                val tail = messages.lastOrNull()
                if (tail != null && tail.role == com.mobileagent.llm.Role.USER && !tail.content.isNullOrBlank()) {
                    messages[messages.size - 1] = tail.copy(content = tail.content + notice)
                }
                return StepTooling(messages = messages, toolDefs = emptyList(), stageClosed = true)
            }
        }
        // 批次 C v1（2026-11-16）：逆向任务按 triage→分析→动态验证→报告推进。
        // 只补一句「下一步」，不强制、不拦截；有界小任务与小步数不打扰。
        if (!boundedReverse) {
            val (reverseHint, nextReverse) =
                ReverseFlowGate.advance(gates.reverseFlow, step, agentSpec.effective, smallScope)
            gates.reverseFlow = nextReverse
            if (reverseHint != null) {
                val reverseTail = messages.lastOrNull()
                if (reverseTail != null && reverseTail.role == com.mobileagent.llm.Role.USER &&
                    !reverseTail.content.isNullOrBlank()
                ) {
                    messages[messages.size - 1] =
                        reverseTail.copy(content = reverseTail.content + "\n\n" + reverseHint)
                }
            }
        }
        // 2026-11-08 P1：复杂任务在**第一步之前**就提醒先给计划，而不是等模型先乱调一轮工具再补提醒。
        if (step == 1 && !chitchat && !noToolChat &&
            AgentLevels.needsPlanFirst(agentSpec.effective, userText)
        ) {
            val pre = "\n\n【客户端·计划提示】这是多步任务：先用一句话说清产物与验收方式（需要时用 plan 记 2–3 步），" +
                "然后**立刻开始第一步**；不要只回计划、不要停下等确认，也不要为了流程反复整理计划。"
            val tail = messages.lastOrNull()
            if (tail != null && tail.role == com.mobileagent.llm.Role.USER && !tail.content.isNullOrBlank()) {
                messages[messages.size - 1] = tail.copy(content = tail.content + pre)
            }
        }
        // 2026-11-10 用户拍板：构建/编译/打包/apk 分析/native 分析类任务，云端开关开启时
        // 第一步先查云端实时能力（有就直接 cloud_run，不先在本机装整套工具链）。
        // 只注入一次（step==1 且本轮还没调用过 cloud_env）；复用"向最后一条 user 追加提示"的机制。
        if (step == 1 && !chitchat && !noToolChat &&
            appSettings.cloudBuildEnabled && toolRegistry.cloudBuildAllowed() &&
            !gates.cloudEnvCalled &&
            CloudPreflight.needed(userText)
        ) {
            appendUserTail(messages, "\n\n" + CloudPreflight.instruction())
        }
        val allToolDefs = toolRegistry.defs(
            refreshMcp = step == 2,
            // 2026-10-27 整改（P1-1）：只暴露核心工具 + 本轮用 use_tools 启用的扩展组。
            // 旧实现每步都把 68 个工具的完整 schema 发一遍（2.7 万字符 / ≈20k token），
            // 而模型通常只用 5~8 个 —— 这是最大的一笔 token 浪费，也是"选错工具"的根源。
            enabledGroups = com.mobileagent.tools.ToolScopeState.groups(conversationId),
        )
        val toolDefs = allToolDefs.filter { def ->
            // 2026-11-07 四档：子代理是否可见只由"实际档位"决定（开发/逆向可见，日常不可见）。
            // 系统提示词的能力目录/能力边界都调同一个函数，避免"提示词说能派、tools 里没有"。
            val subagentVisible = AgentLevels.subagentToolsExposed(agentSpec.effective)
            val subagentAllowed = subagentVisible ||
                (def.name != "spawn_agent" && def.name != "spawn_agents" && def.name != "apply_draft")
            // 开发/逆向档不做领域裁剪（本域工具全开放）；日常档仍按任务域省 token。
            val domainAllowed = subagentVisible || def.name !in domainHiddenTools
            // 2026-11-10：有界逆向不再隐藏 web_search（硬收口一并移除，靠提示约束）。
            val scopeAllowed = def.name !in taskHiddenTools
            subagentAllowed && domainAllowed && scopeAllowed
        }
        // 硬预算已取消（用户 2026-10-27："不要限制步数"）：工具永远照常提供。
        return StepTooling(messages = messages, toolDefs = toolDefs)
    }

    /** 把客户端提示追加到最后一条 user 消息尾部（只影响本次请求，不落库）。 */
    private fun appendUserTail(messages: ArrayList<LlmMessage>, notice: String) {
        val tail = messages.lastOrNull() ?: return
        if (tail.role == com.mobileagent.llm.Role.USER && !tail.content.isNullOrBlank()) {
            messages[messages.size - 1] = tail.copy(content = tail.content + notice)
        }
    }

    /**
     * 单步流式生成（原 `run()` flow lambda 783~917 行整体搬出，行为不变）：
     * 视觉渠道切换 / 静默重连 / 上下文超限压缩重发 / 多 Key 故障转移 / 半截内容落库。
     *
     * 协作式停止：**流式每个事件**都检查一次停止请求（长任务"输出中"点暂停最快生效的安全点），
     * 检查命中 → 抛 CancellationException（与硬取消走同一条收尾链路）。
     *
     * @throws CancellationException 被取消（含协作式停止）时抛出，由 run() 的 catch 收尾
     * @throws Throwable 其它不可恢复错误原样上抛（与拆分前一致）
     */
    /**
     * 2026-11-20（用户拍板）：上游报"超出上下文"时，多数供应商会在错误里写出真实窗口
     * （如 `maximum context length is 131072 tokens`）。读到了就落盘，之后不再靠兜底值猜：
     * 自配渠道（中转站/自建端点）的模型列表接口通常不返回窗口，以前只能按默认值跑。
     *
     * - 用户手动设过窗口 → 只提示建议值，不覆盖（尊重用户设置）；
     * - 当前是接口值/默认值 → 直接写进该模型的窗口设置（来源标"自动识别"）；
     * - 已经切过渠道/Key（[allowLearn] = false）→ 报错可能来自别家渠道，不写盘只压缩重试。
     *
     * 返回一句给用户看的话；读不到返回 null（保持原来的"压缩后重试"文案）。
     */
    private suspend fun noteContextLimitFromOverflow(t: Throwable, allowLearn: Boolean): String? {
        val parsed = parseContextLimitFromError(t.message) ?: return null
        if (!allowLearn) return null
        val (effective, source) = runCatching { settings.effectiveContextWindowWithSource() }
            .getOrNull() ?: return null
        val manual = isManualWindowSource(source)
        val pretty = com.mobileagent.util.TokenText.format(parsed)
        return when (val decision = decideContextLimitLearning(parsed, effective, manual)) {
            is ContextLimitLearning.Applied -> {
                runCatching {
                    val s = settings.settings.first()
                    val existing = settings.modelOverride(s.providerId, s.model)
                    settings.saveModelOverride(
                        s.providerId,
                        s.model,
                        (existing ?: com.mobileagent.llm.ModelOverride()).copy(
                            contextWindow = decision.tokens,
                            contextWindowAuto = true,
                        ),
                    )
                }
                "这个渠道实际支持 $pretty tokens 上下文，已自动按它调整；正在压缩历史后重试这一步…"
            }
            is ContextLimitLearning.SuggestOnly -> {
                val current = com.mobileagent.util.TokenText.format(decision.current)
                "这个渠道实际支持 $pretty tokens 上下文，比你设置的 $current 小；" +
                    "建议到「模型与渠道 → 高级设置 → 上下文窗口」改成 $pretty。这次先压缩后重试…"
            }
            ContextLimitLearning.None -> null
        }
    }

    private suspend fun streamOneTurn(
        conversationId: Long,
        step: Int,
        configIn: com.mobileagent.llm.LlmConfig,
        messagesIn: ArrayList<LlmMessage>,
        toolDefs: List<LlmToolDef>,
        routes: List<com.mobileagent.llm.ChannelRoute>,
        failover: com.mobileagent.llm.KeyFailoverSession?,
        lastText: String?,
        contextWindow: Int,
        flowFlags: RunFlowFlags,
        emitEvent: suspend (AgentEvent) -> Unit,
        rebuild: suspend (Int?) -> ArrayList<LlmMessage>,
    ): StreamTurn {
        val textBuilder = StringBuilder()
        val thinkingBuilder = StringBuilder()
        var completed: StreamEvent.Completed? = null
        var cancelled: CancellationException? = null
        // 上下文超限（HTTP 400）不该直接判任务死刑：先压缩，再用压缩后的上下文重发一次。
        // 实测教训：长任务跑到中段被上游拒一次，用户看到的就是"任务断了"。
        var overflowRetried = false
        // 历史里 assistant tool_calls 与 tool 结果配对损坏（上游 400）也只重试一次：
        // 2026-10-31 真机 49 步任务末尾出现过一次，后面每一步都会 400 → 整轮失败。
        var pairingRetried = false
        // 2026-11-18 Codex 式自动重试（用户要求：上游断开别直接停，自动重连）：
        // - 同渠道退避重试（还没吐过内容的失败）：1s/2s/4s/8s/16s，最多 5 次；
        //   单渠道用户以前一抖动整轮就断，现在先原地自愈。
        // - 断点自动续写（已吐内容后断）：把半截回答放进上下文自动发「继续」，
        //   最多 2 次；续写成功时把半截拼回答文（Completed.fullText）保证落库完整。
        var sameRouteRetries = 0
        var autoContinueCount = 0
        var autoContinueText = ""
        var autoContinueThinking = ""
        var config = configIn
        var messages = messagesIn
        // 这一步的生成耗时（含静默重连/超限重试的等待——用户等掉的时间都算进去）
        val llmStartedAt = System.currentTimeMillis()
        while (true) {
            StopBoundary.throwIfRequested(conversationId)
            textBuilder.clear()
            thinkingBuilder.clear()
            completed = null
            // 第三步：这一轮消息带图片时，只允许切到「支持视觉」的渠道。
            // 若当前渠道模型看不了图但存在能看图的备用渠道 → 主动切过去；
            // 没有能看图的备用渠道 → 不切换（换了也 400，属于"换了没用"）。
            // 折中说明：系统提示词/能力判断仍按任务开始时的渠道生成，这里只做路线过滤。
            val requireVision = com.mobileagent.llm.VisionRoutePolicy.hasImages(messages)
            val allowedVisionRoutes =
                com.mobileagent.llm.VisionRoutePolicy.allowedSwitchIndices(routes, requireVision)
            if (requireVision && failover != null &&
                !routes[failover.currentIndex].supportsVision
            ) {
                val switched = failover.switchToAllowed(allowedVisionRoutes ?: emptySet())
                if (switched != null) {
                    val route = routes[switched]
                    config = route.config
                    emitEvent(
                        AgentEvent.RunNotice(
                            "当前渠道模型不支持图片，已切换到 " +
                                route.label + "（" + route.model + "）…",
                        ),
                    )
                }
            }
            try {
                client.streamChat(config, messages, toolDefs).collect { event ->
                    // 2026-10-31 协作式停止：每收到一块数据检查一次——长任务"输出中"点暂停时，
                    // 这是最快也最安全的安全边界（不必等 15s watchdog 硬取消）。
                    StopBoundary.throwIfRequested(conversationId)
                    when (event) {
                        is StreamEvent.ThinkingDelta -> {
                            thinkingBuilder.append(event.text)
                            emitEvent(AgentEvent.ThinkingDelta(step, event.text))
                        }

                        is StreamEvent.TextDelta -> {
                            textBuilder.append(event.text)
                            emitEvent(AgentEvent.TextDelta(step, event.text))
                        }

                        is StreamEvent.Completed -> completed = event
                        // 连接还活着（收到上游字节）：只是心跳，不需要展示
                        is StreamEvent.Heartbeat -> Unit
                        // 静默重连：让用户看见"在自愈"，而不是等到最后收到一个失败。
                        // 2026-11-19 降噪（图3 投诉"都断开多少遍"）：只提示第一次，
                        // 后续重连静默进行（最多 5 次，自愈成功用户无感即最优体验）。
                        is StreamEvent.SilentRetry -> if (event.attempt <= 1) {
                            emitEvent(AgentEvent.RunNotice("上游无响应，自动重连中（最多 5 次）…"))
                        } else {
                            Unit
                        }
                    }
                }
                break
            } catch (ce: CancellationException) {
                cancelled = ce
                break
            } catch (t: Throwable) {
                // ① 上下文超限：先尝试从上游报错里读出真实窗口（自配渠道接口不返回窗口时很有用），
                //    再压缩后重发这一步。
                if (isContextOverflow(t) && !overflowRetried) {
                    overflowRetried = true
                    flowFlags.contextOverflow = true
                    emitEvent(
                        AgentEvent.RunNotice(
                            noteContextLimitFromOverflow(
                                t,
                                // 已经切过渠道/Key 时，报错可能来自另一家渠道：不写盘，避免把 B 家窗口记到 A 家
                                allowLearn = (failover?.switchCount ?: 0) == 0,
                            )
                                ?: "上下文超出模型窗口，正在压缩历史后重试这一步…",
                        ),
                    )
                    // 2026-11-09 修复：不要把 contextWindow 当成“实际已用 token”传给 rebuild——
                    // 它会被当成 used 参与压缩判断/界面展示，出现“才用 8% 就显示已用 1048k 并压缩”。
                    // 强制压缩由 flowFlags.contextOverflow 驱动，这里只需重建历史。
                    messages = rebuild(null)
                    continue
                }
                // ①-b 历史配对损坏（HTTP 400：assistant tool_calls 缺 tool 响应）：
                // 长任务里一旦出现，后面每一步都会 400。DB 是配对的真相来源 → 重建历史后重试一次。
                if (!pairingRetried && isToolPairingError(t)) {
                    pairingRetried = true
                    flowFlags.contextOverflow = false
                    emitEvent(
                        AgentEvent.RunNotice("对话历史里的工具调用配对异常，正在重建历史后重试这一步…"),
                    )
                    // 2026-11-09 修复：历史配对损坏只需重建历史；旧实现把 contextWindow 当 used → 低占用也触发压缩。
                    messages = rebuild(null)
                    continue
                }
                // ② 多 Key / 多渠道：该错误换一把 Key 或换一个渠道可能就好了。
                //    **但已经吐过内容就绝不整轮重发** —— 否则界面会出现"两段回答拼接"，
                //    而且用户要为同一份输入付两次钱（协议审计 P1-3）。已产出时走 ③ 半截保存。
                val previous = failover?.currentIndex ?: 0
                val hasPartialOutput = textBuilder.isNotEmpty() || thinkingBuilder.isNotEmpty()
                // ①-c（2026-11-18）同渠道退避重试：可重试错误（网络抖动/5xx/连接重置）在
                // 同一渠道直接重发——比切渠道温和（不动粘性路由），单渠道用户也能自愈。
                // 429 除外：限流有自己的冷却语义，快速重试只会更糟，交给下面的换渠道逻辑。
                // 前提与 ② 相同：还没吐过内容（有输出走 ③，整步重发会两段拼接+重复付费）。
                if (!hasPartialOutput && sameRouteRetries < 5 &&
                    com.mobileagent.llm.KeyFailoverPolicy.shouldSwitch(t) &&
                    !com.mobileagent.llm.KeyFailoverPolicy.isRateLimited(t)
                ) {
                    sameRouteRetries++
                    val backoffMs = 1000L shl (sameRouteRetries - 1)
                    emitEvent(
                        AgentEvent.RunNotice(
                            "上游连接异常，" + (backoffMs / 1000) + " 秒后第 " +
                                sameRouteRetries + "/5 次自动重试…",
                        ),
                    )
                    delay(backoffMs)
                    continue
                }
                val nextRoute = if (hasPartialOutput) {
                    null
                } else {
                    failover?.onFailure(t, allowed = allowedVisionRoutes)
                }
                if (nextRoute != null) {
                    val route = routes[nextRoute]
                    config = route.config
                    val message = if (routes[previous].providerId == route.providerId) {
                        "当前 Key 不可用，已切换到备用 Key（" +
                            (nextRoute + 1) + "/" + routes.size + "）…"
                    } else {
                        "当前渠道不可用，已切换到 " + route.label +
                            "（" + route.model + "）…"
                    }
                    emitEvent(AgentEvent.RunNotice(message))
                    continue
                }
                // ③ 网络中断但已经吐了一部分：把已生成内容落库，别让用户白等（KAI-04）
                // 2026-11-08：半截落库同样清洗工具标记（conv19 同形态；落库/展示前就要干净）
                // 2026-11-18：先自动续写（最多 2 次）——把半截回答放进上下文、自动发「继续」，
                // 用户不用守着手动点「继续生成」；续写次数用完才走半截落库收尾（原行为）。
                val partialText = com.mobileagent.util.ToolMarkupSanitizer.strip(textBuilder.toString())
                val partialThinking = thinkingBuilder.toString().trimEnd()
                if (autoContinueCount < 2 &&
                    (partialText.isNotBlank() || partialThinking.isNotBlank()) &&
                    com.mobileagent.llm.KeyFailoverPolicy.shouldSwitch(t)
                ) {
                    autoContinueCount++
                    autoContinueText += partialText
                    autoContinueThinking += partialThinking
                    emitEvent(
                        AgentEvent.RunNotice(
                            "网络中断，已保留生成内容，自动从断点继续（第 " +
                                autoContinueCount + "/2 次）…",
                        ),
                    )
                    // 把半截回答作为 assistant 前缀放进上下文，再发一条「继续」指令：
                    // 模型基于已生成内容接着写，不重复（与手动「继续生成」同一话术）。
                    messages.add(
                        com.mobileagent.llm.LlmMessage(
                            com.mobileagent.llm.Role.ASSISTANT,
                            partialText.ifBlank { partialThinking },
                        ),
                    )
                    messages.add(
                        com.mobileagent.llm.LlmMessage(
                            com.mobileagent.llm.Role.USER,
                            "继续刚才中断的回答：从中断处接着写，不要重复已经生成过的内容。",
                        ),
                    )
                    continue
                }
                if (partialText.isNotBlank() || partialThinking.isNotBlank()) {
                    withContext(NonCancellable) {
                        conversations.addAssistantMessage(
                            conversationId = conversationId,
                            text = partialText,
                            toolCalls = emptyList(),
                            thinking = partialThinking.takeIf { it.isNotBlank() },
                            modelId = config.model,
                            elapsedMs = System.currentTimeMillis() - llmStartedAt,
                        )
                        // Wave2-A：同样是结构化收尾（完成/未完成/卡点/下一步），
                        // 而不是只给一句"网络中断"让用户自己猜能不能继续。
                        // 2026-11-19 降噪：本轮第 2+ 次中断不再重复完整红卡（图3 满屏
                        // "断开"卡的来源），只给一行轻提示；断点续写能力不变。
                        flowFlags.netDrops += 1
                        if (flowFlags.netDrops <= 1) {
                            conversations.addErrorMessage(
                                conversationId,
                                buildStructuredSummary(
                                    title = "本轮未完成（已保留已生成内容）",
                                    lastText = partialText.takeIf { it.isNotBlank() },
                                    steps = step,
                                    problem = "网络/上游在生成中途断开：" + (t.message ?: t.javaClass.simpleName),
                                    nextStep = "点「继续生成」从断点接着写，或点「整段重来」重新生成。",
                                ),
                            )
                        } else {
                            conversations.addErrorMessage(
                                conversationId,
                                "又一次网络中断（本轮第 ${flowFlags.netDrops} 次，弱网/上游不稳）。" +
                                    "已生成内容保留，点「继续」接着写。",
                            )
                        }
                    }
                    emitEvent(AgentEvent.RunFailed("网络中断：已保留已生成内容，可从断点继续"))
                    return StreamTurn.Aborted
                }
                throw t
            }
        }

        if (cancelled != null) {
            // 2026-11-08：用户停止时的半截内容同样清洗工具标记后再落库。
            val partial = com.mobileagent.util.ToolMarkupSanitizer.strip(textBuilder.toString())
            if (partial.isNotBlank()) {
                withContext(NonCancellable) {
                    conversations.addAssistantMessage(conversationId, "$partial\n\n[已停止]", emptyList())
                }
            }
            throw cancelled
        }
        return StreamTurn.Done(
            // 2026-11-18 自动续写：把断流前的半截拼回答文——UI 的 TextDelta 已实时显示过
            // 「半截 + 续写」，落库文本（completed.fullText）必须同口径，否则聊天记录只剩后半段。
            completed = completed?.let { it.copy(fullText = autoContinueText + it.fullText) },
            config = config,
            messages = messages,
            thinkingFallback = autoContinueThinking + thinkingBuilder.toString(),
        )
    }

    /**
     * 「本步没有工具调用」时的收口决策（原 `run()` flow lambda 1147~1239 行整体搬出）：
     * 截断续写 / 专家档 verifier 闸门 / 计划图闸门 / 证据闸门，全部保持拆分前的判断顺序与文案。
     */
    private suspend fun afterNoToolCalls(
        step: Int,
        finishReason: String?,
        /** 本步模型的可见正文（已清洗）；为空=只有内部思考/工具标记。 */
        assistantText: String,
        messages: ArrayList<LlmMessage>,
        evidence: EvidenceGate.State,
        agentSpec: AgentLevelSpec,
        /** 本轮是否真的把子代理工具暴露给了模型（单一口径见 AgentLevels.subagentToolsExposed）。 */
        subagentUsable: Boolean,
        canSeeScreen: Boolean,
        uiTask: Boolean,
        gates: RunGateCounters,
        verifierCallsTotal: Int,
        /** 本轮工作模式（计划/目标模式有额外闸门；2026-11-02）。 */
        mode: ChatMode,
        emitEvent: suspend (AgentEvent) -> Unit,
        conversationId: Long,
    ): AfterNoToolCalls {
        StopBoundary.throwIfRequested(conversationId)
        // 2026-11-08：阶段收口后不再让证据闸门/计划图继续拖循环（否则每多一轮 ~20k tokens）。
        // 但空答复/只有过程话不能直接 FinishRun——否则真机出现"阶段收口 + 没有最终结论"（逆向任务实测）。
        if (gates.stageClosed) {
            // 2026-11-08 晚修复：阶段收口时如果计划还有未完成步骤，"现在跑通…"这类进度句不能直接当最终答复
            // （真机：用户看到每轮跑 4 步就"自己断了"）。这里至少补一次明确结论（完成/未完成+卡点+下一步）。
            val stagePlanOpen = runCatching { PlanStore.load(appContext, conversationId) }
                .getOrNull()?.steps.orEmpty()
                .count { it.status != PlanStore.STATUS_DONE && it.status != PlanStore.STATUS_FAILED }
            if (gates.stageConclusionNudges < 1 &&
                (StageConclusion.looksLikeProgressOnly(assistantText) || stagePlanOpen > 0)
            ) {
                gates.stageConclusionNudges += 1
                emitEvent(AgentEvent.RunNotice("阶段预算已到：已要求直接给最终结论"))
                messages.add(
                    LlmMessage(
                        Role.USER,
                        "【客户端·收口】阶段预算已到，这是最后一步：请直接给用户最终结论（是否/能否/结果 + 证据 + 未验证项），" +
                            if (stagePlanOpen > 0) {
                                "计划还有 " + stagePlanOpen + " 步未完成，请明确说明未完成的部分，以及用户要接着做时该说什么（例如回复「继续」）。" +
                                    "不要再写\"下一步/重试/继续/重新开始\"之类的过程话，也不要假装完成。"
                            } else {
                                "不要再写\"下一步/重试/继续/重新开始\"之类的过程话，也不要假装完成。"
                            },
                    ),
                )
                return AfterNoToolCalls.ContinueLoop
            }
            if (assistantText.isNotBlank()) return AfterNoToolCalls.FinishRun
        }
        // 拒绝消化器（2026-11-15 用户拍板：从"仅逆向档重试 2 次"升级为**全档位三层**）——
        // ① 检测到拒绝话术 → 追加"按技术实质重述任务"指令自动重试（每渠道最多 2 次），拒绝不透传给用户；
        // ② 仍拒绝且有多渠道 → 返回 ContinueLoopOnNewChannel，由调用方强制切下一条渠道（每任务一次）；
        // ③ 渠道也用尽/单渠道 → 如实提示用户换渠道，不假装成功。
        // 上游 API 层内容过滤（finish_reason=content_filter，正文常为空）同样触发第 ① 层。
        // 边界：重试的本质是把工程分析类任务用准确的技术术语重新表达；实质有害的请求
        // 由 retryMessage 里的边界句要求模型说明边界并给合规替代方案（与 2026-11-10 产品红线一致）。
        val refusalVerdict = com.mobileagent.agent.mode.RefusalGuard.detect(assistantText)
        val refusalTriggered = refusalVerdict.refused ||
            finishReason?.lowercase()?.contains("content_filter") == true
        if (refusalTriggered) {
            if (gates.refusalNudges < com.mobileagent.agent.mode.RefusalGuard.MAX_REWRITE_NUDGES) {
                gates.refusalNudges += 1
                val reasonText = refusalVerdict.reason.ifBlank { "上游内容过滤" }
                emitEvent(
                    AgentEvent.RunNotice("检测到拒绝话术（" + reasonText + "），已要求按技术实质重述任务并继续"),
                )
                messages.add(
                    LlmMessage(
                        Role.USER,
                        com.mobileagent.agent.mode.RefusalGuard.retryMessage(gates.refusalNudges),
                    ),
                )
                return AfterNoToolCalls.ContinueLoop
            }
            if (!gates.refusalChannelSwitched) {
                gates.refusalChannelSwitched = true
                // 新渠道重新给满重写机会（每渠道 2 次）；渠道切换决策在调用方执行。
                gates.refusalNudges = 0
                emitEvent(AgentEvent.RunNotice("本渠道反复拒绝此类任务，正在切换渠道重试…"))
                return AfterNoToolCalls.ContinueLoopOnNewChannel
            }
            // 渠道已切过仍拒绝：不再拦截，把这条拒绝按原样走既有收尾流程，交给用户如实判断。
            emitEvent(AgentEvent.RunNotice(com.mobileagent.agent.mode.RefusalGuard.exhaustedNotice()))
        }
        // 输出达到长度上限（finish_reason=length/max_tokens）：模型被截断了，
        // 不提示的话用户会看到"说到一半没了"（审计 P2-4）。只自动续一次，防死循环。
        val truncated = isTruncatedFinishReason(finishReason)
        if (truncated && gates.lengthNudges < 1) {
            gates.lengthNudges += 1
            emitEvent(AgentEvent.RunNotice("输出达到长度上限，已要求模型从断点继续"))
            messages.add(
                LlmMessage(
                    Role.USER,
                    "上一步输出因长度限制被截断。请从断点继续，不要重复已写内容；内容长就分段输出。",
                ),
            )
            return AfterNoToolCalls.ContinueLoop
        }
        // 空答复补交（2026-11-06 真机 A/B 两次复现：dice 任务里模型只输出内部思考就结束——
        // 没有正文、没有工具调用。旧逻辑会把**更早的进度句**当成最终答复，用户看到「已完成」
        // 却没有结果/路径/验证说明。这里要求模型补一次可见答复；最多 2 次，仍为空由 finalizeRun
        // 给明确提示并如实标注，绝不再把过程句冒充最终答复。）
        if (shouldNudgeEmptyAnswer(assistantText, gates.emptyAnswerNudges)) {
            gates.emptyAnswerNudges += 1
            emitEvent(AgentEvent.RunNotice("模型没有给出可见答复，已要求补交"))
            messages.add(
                LlmMessage(
                    Role.USER,
                    // 话术正文搬云端（agent.gate.empty_answer），本地只留短兜底。
                    CloudText.text(
                        "agent.gate.empty_answer",
                        "上一步只有内部思考，没有给用户可见的答复。请直接用文字给出最终答复：" +
                            "做了什么、文件路径、验证了什么、还有什么没完成；除非确实还缺关键一步，不要再调用工具。",
                    ),
                ),
            )
            return AfterNoToolCalls.ContinueLoop
        }
        // 开发/逆向档质量闸门：改了文件却一轮独立验收都没做 → 提醒一次先派 verifier / 或说明理由。
        // 只提醒一次，不无限循环；子代理不可见时由证据闸门兜底。
        if (AgentLevels.subagentToolsExposed(agentSpec.effective) && subagentUsable &&
            !gates.expertVerifierNudged && verifierCallsTotal == 0 && evidence.mutated
        ) {
            gates.expertVerifierNudged = true
            messages.add(
                LlmMessage(
                    Role.USER,
                    // 2026-10-28：话术正文搬云端（agent.gate.expert_verifier），本地只留短兜底。
                    CloudText.text(
                        "agent.gate.expert_verifier",
                        "【独立验收闸门】改了文件但未独立验收：先派 verifier 或说明理由。",
                    ),
                ),
            )
            emitEvent(AgentEvent.RunNotice("开发/逆向档：改了文件但未独立验收，已要求补 verifier 或说明理由"))
            return AfterNoToolCalls.ContinueLoop
        }
        // 计划图验收闸门（2026-10-27 用户要求「计划图 + 验收器」）：计划还有未完成步骤时，
        // 提醒模型"别悄无声息地收口"，最多提醒 2 次。
        //
        // 2026-11-02 真机事故修正：这条话术以前是**命令句**（"不要收口：继续执行"），
        // 用户明确要求停止、模型也已停下后，它仍把模型推回去继续跑（用户体感：它自己恢复了）。
        // 停止/继续的决定权归模型（语义理解），闸门只提供事实与判断依据，不下命令。
        val taskPlan = runCatching {
            com.mobileagent.agent.PlanStore.load(appContext, conversationId)
        }.getOrNull()
        val planStepCount = taskPlan?.steps?.size ?: 0
        // 2026-11-10：failed/blocked 必须带原因（evidence）才算收口；没原因的"失败"仍然是未完成。
        val openSteps = taskPlan?.steps.orEmpty().filter { RunCompletionGate.isPlanStepOpen(it) }

        // 2026-11-02 计划/目标模式改造：收口前必须先有计划（两个模式都不允许"没有计划就干完"）。
        // 计划模式下用户在确认卡点了「按此计划执行」→ 本轮剩余步骤按执行模式继续（写操作已在
        // ToolRegistry 放行），不再走"只读探查即收口"的分支。
        val planConfirmed = mode == ChatMode.PLAN &&
            com.mobileagent.tools.RunModeHolder.planConfirmed(conversationId)
        val effectiveMode = if (mode == ChatMode.PLAN && planConfirmed) ChatMode.DEFAULT else mode

        if (ModePolicy.requiresPlanBeforeFinish(mode) && planStepCount == 0 && !planConfirmed) {
            if (mode == ChatMode.PLAN && gates.planModeNudges < 2) {
                gates.planModeNudges += 1
                emitEvent(AgentEvent.RunNotice("计划模式：还没有计划，已要求先输出分步计划"))
                messages.add(LlmMessage(Role.USER, ModePolicy.planModeNeedsPlanMessage()))
                return AfterNoToolCalls.ContinueLoop
            }
            if (mode == ChatMode.GOAL && gates.goalPlanNudges < 2) {
                gates.goalPlanNudges += 1
                emitEvent(AgentEvent.RunNotice("目标模式：还没有计划，已要求先建立计划"))
                messages.add(LlmMessage(Role.USER, ModePolicy.goalModeNeedsPlanMessage()))
                return AfterNoToolCalls.ContinueLoop
            }
        }

        // 计划模式（未确认）：只读探查 + 产出计划即收口（本轮没有任何改动，跳过证据闸门），
        // 由 UI 显示「计划已生成 · 开始执行」等用户确认。
        if (mode == ChatMode.PLAN && !planConfirmed) {
            if (planStepCount > 0) emitEvent(AgentEvent.RunNotice(ModePolicy.PLAN_READY_NOTICE))
            return AfterNoToolCalls.FinishRun
        }

        // 计划图验收闸门：默认最多打回 3 次（2026-11-10 由 2 提高；目标模式仍按 4），
        // 用尽后按「未完成」收尾（finalizeRun 会写 partial + 持久 NOTICE）。
        val planBlockLimit = maxOf(3, ModePolicy.planBlockLimit(effectiveMode))
        if (openSteps.isNotEmpty() && gates.planGateBlocks < planBlockLimit) {
            gates.planGateBlocks += 1
            val openMessage = if (mode == ChatMode.GOAL) {
                ModePolicy.goalModeOpenPlanMessage(
                    openSteps.size,
                    openSteps.take(8).joinToString("；") { "${it.id}. ${it.title}" },
                )
            } else {
                // 2026-10-28：话术正文搬云端（agent.gate.plan_open），占位符换成运行时事实。
                CloudText.text(
                    "agent.gate.plan_open",
                    "【计划状态】还有 <count> 步未完成（<steps>）。先判断用户当前意图：" +
                        "如果用户已经要求停止/暂停，就保持停止、如实说明计划已暂停，不要继续执行；" +
                        "如果用户仍在推进任务，则继续完成并写 evidence。",
                    "count" to openSteps.size,
                    "steps" to openSteps.take(8).joinToString("；") { "${it.id}. ${it.title}" },
                )
            }
            messages.add(LlmMessage(Role.USER, openMessage))
            emitEvent(
                AgentEvent.RunNotice(
                    if (mode == ChatMode.GOAL) "目标模式：计划未完成，已要求继续推进"
                    else "计划图还有未完成步骤，已提醒模型确认是否继续",
                ),
            )
            return AfterNoToolCalls.ContinueLoop
        }
        if (openSteps.isNotEmpty()) {
            emitEvent(AgentEvent.RunNotice("计划图仍有 ${openSteps.size} 步未完成，本轮结论可能不完整"))
        }
        if (mode == ChatMode.GOAL && planStepCount > 0 && openSteps.isEmpty()) {
            emitEvent(AgentEvent.RunNotice("目标模式：计划已全部完成（$planStepCount/$planStepCount）"))
        }

        // Todo 闸门（2026-11-10，仅本轮建/改过 todo 时生效）：存在 pending/in_progress 不得完成；
        // 删除未完成 todo 需要显式确认（confirm_delete=true），否则要求加回清单。
        if (gates.todoTouched) {
            val openTodos = RunCompletionGate.todoOpenCount(gates.todoItems)
            val needDeleteConfirm = gates.todoRemovedOpen.isNotEmpty() && !gates.todoDeleteConfirmed
            if ((openTodos > 0 || needDeleteConfirm) && gates.todoGateBlocks < 2) {
                gates.todoGateBlocks += 1
                val message = RunCompletionGate.todoGateMessage(
                    openTodos,
                    if (needDeleteConfirm) gates.todoRemovedOpen else emptyList(),
                )
                emitEvent(AgentEvent.RunNotice("Todo 闸门：任务清单还有未完成项，已要求先收口"))
                messages.add(LlmMessage(Role.USER, message))
                return AfterNoToolCalls.ContinueLoop
            }
            if (openTodos > 0 || needDeleteConfirm) {
                emitEvent(AgentEvent.RunNotice("Todo 闸门：清单仍有未完成项，本轮按未完成收尾"))
            }
        }

        // 强验收闸门（2026-11-10）：read_file/list_dir/截图之类弱证据不再算验收。
        // 本轮有写入、但最后一次写入之后没有强验收 → 打回最多 2 次；用尽后按未完成收尾。
        val needsStrongEvidence = agentSpec.evidenceGate && EvidenceGate.needsStrongEvidence(evidence)
        if (needsStrongEvidence && gates.strongEvidenceBlocks < 2) {
            gates.strongEvidenceBlocks += 1
            emitEvent(AgentEvent.RunNotice("验收闸门：本轮有改动但缺少可核验的验收，已要求补验收"))
            gates.evidenceInstruction = EvidenceGate.strongInstruction()
            messages.add(LlmMessage(Role.USER, gates.evidenceInstruction!!))
            return AfterNoToolCalls.ContinueLoop
        }
        if (needsStrongEvidence) {
            emitEvent(AgentEvent.RunNotice("验收闸门：本轮有改动但没有强验收，结论按未完成处理"))
        }

        // 证据闸门按执行深度生效：快速档不拦（用户要的就是快），标准/专家档才要求补验证。
        // 2026-10-27（用户要求）：模型看不到截图时，不再强制"截图/diff"——它拿不到视觉信息，
        // 强求只会逼出"为了过闸而截图/像素猜图"。此时 UI 证据降级为可读证据（dump/log/构建输出）。
        val needsUi = agentSpec.uiEvidenceGate && uiTask && canSeeScreen &&
            EvidenceGate.needsUiEvidence(evidence)
        val blockLimit = if (needsUi) {
            agentSpec.evidenceBlockLimit + 1
        } else {
            agentSpec.evidenceBlockLimit
        }
        val needBlock = needsUi && gates.evidenceBlocks < blockLimit
        if (needBlock) {
            gates.evidenceBlocks += 1
            emitEvent(AgentEvent.RunNotice("证据闸门：还没验收就收尾，已要求先补证据"))
            gates.evidenceInstruction = EvidenceGate.uiInstruction()
            messages.add(LlmMessage(Role.USER, gates.evidenceInstruction!!))
            return AfterNoToolCalls.ContinueLoop
        }
        if (needsUi) {
            emitEvent(AgentEvent.RunNotice("证据闸门：本轮改了界面但没有截图/diff 证据，结论可能未经验证"))
        }
        return AfterNoToolCalls.FinishRun
    }

    /**
     * 任务正常完成后的收尾（原 `run()` flow lambda 1576~1615 行整体搬出）：
     * 回 KAI 前台 / 未验收提示 / 自动档轨迹 / running 日志收口 / RunCompleted。
     */
    private suspend fun finalizeRun(
        conversationId: Long,
        userText: String,
        lastText: String?,
        /** 最后一步（无工具调用）模型自己写的可见正文；为空=只有内部思考（2026-11-06）。 */
        finalStepText: String?,
        stepsRun: Int,
        agentSpec: AgentLevelSpec,
        requestedLevel: AgentLevel,
        levelTrail: String,
        evidence: EvidenceGate.State,
        /** 本轮 todo 最终清单（没建过 = 空；用于「未完成」判定与“继续”语义）。 */
        todoItems: List<TodoItem>,
        uiTask: Boolean,
        canSeeScreen: Boolean,
        runTag: String,
        emitEvent: suspend (AgentEvent) -> Unit,
        gates: RunGateCounters,
    ) {
        // 任务结束自动回 KAI：**只在操作过界面的任务**里收回（UI 自动化结束后用户需要回来确认）。
        // 2026-11-08 发布前验收修复：原来的"任何后台任务完成都抢前台"会让"任务完成通知"永远发不出来
        // （真机复现：后台跑完 0 通知，App 自己跳回前台），也会打断用户正在用的其它 App。
        if (uiTask && !com.mobileagent.util.AppForeground.isForeground) {
            runCatching {
                appContext.startActivity(
                    android.content.Intent(appContext, com.mobileagent.MainActivity::class.java)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
            }
        }
        // UI/网页任务：如果两轮提醒后仍没有截图/结构 diff，明确告诉用户"未验收"，不静默放过。
        // Wave2-A：收尾不再只加一句 ⚠️，而是给结构化总结（完成/未完成/卡点/下一步），
        // 让用户知道差什么证据、怎么补，而不是自己猜"到底做完没有"。
        // 2026-11-06 真机 A/B：模型偶尔只思考不回答（无正文），旧逻辑把更早的进度句当最终答复。
        // 这里显式区分"最后一步的正文"与"过程里出现过的最长文本"，没有最终答复就如实标注。
        // 2026-11-08：最终答复出口再兜一次工具标记清洗（conv19 同形态；上游已是清洗值，这里防回归）。
        var finalText = com.mobileagent.util.ToolMarkupSanitizer.strip(composeFinalAnswer(finalStepText, lastText))
        if (finalStepText.isNullOrBlank()) {
            emitEvent(AgentEvent.RunNotice("模型没有给出最终答复，已按过程摘要如实收口"))
            withContext(NonCancellable) {
                runCatching { conversations.addNoticeMessage(conversationId, EMPTY_FINAL_NOTICE) }
            }
        }
        // 批次 C v1（2026-11-16）：逆向流程走没走完，收尾如实提示；只提示，不改变完成判定。
        // 2026-11-18 修误报：closingNote/recordAll 不看档位——普通开发任务的
        // write_file/browser 调用也被记成"阶段"，跑够 8 步就误提示「逆向流程还缺
        // 动态验证」（实测：Chrome 恐龙小游戏任务收到该提示）。收口处补档位守卫。
        if (agentSpec.effective == com.mobileagent.agent.AgentLevel.REVERSE) {
            ReverseFlowGate.closingNote(gates.reverseFlow, stepsRun)?.let { note ->
                emitEvent(AgentEvent.RunNotice(note))
                withContext(NonCancellable) {
                    runCatching { conversations.addNoticeMessage(conversationId, note) }
                }
            }
        }
        // 无视觉时 UI 截图证据不再强制（可读证据即可）；见循环内 needsUi 的同一口径。
        // 2026-11-10：完成判定改为「计划收口 + todo 收口 + 强验收」三条；弱证据（读文件/截图预览）
        // 不再计入验收，缺口用持久 NOTICE 如实告知，绝不把半成品标成 completed。
        val planForCompletion = runCatching {
            com.mobileagent.agent.PlanStore.load(appContext, conversationId)
        }.getOrNull()
        val verdict = RunCompletionGate.evaluate(
            planOpen = RunCompletionGate.planOpenCount(planForCompletion?.steps.orEmpty()),
            todoOpen = RunCompletionGate.todoOpenCount(todoItems),
            mutated = evidence.mutated,
            strongVerified = !EvidenceGate.needsStrongEvidence(evidence),
        )
        val uiEvidenceGap =
            agentSpec.uiEvidenceGate && uiTask && canSeeScreen && EvidenceGate.needsUiEvidence(evidence)
        if (uiEvidenceGap) {
            val problem = AcceptanceGate.gapProblem(true, userText)
            // 2026-10-27 整改（P0-4c）：这条只是**告知**，不再打回任务，措辞也改成用户能懂的。
            val gapSummary = "（提示）$problem 结论如有风险，可以让它补一次验证。"
            finalText += "\n\n" + gapSummary
            // 复审 P1-4：RunCompleted.finalText 在 RunCoordinator 里被丢弃（只有清 lastRunError），
            // 以前这段总结用户根本看不到。落一条 NOTICE 进会话（持久化 + 聊天可见）。
            if (verdict.incomplete) {
                withContext(NonCancellable) {
                    runCatching { conversations.addNoticeMessage(conversationId, gapSummary) }
                }
            }
        }
        if (verdict.incomplete) {
            val incompleteNotice = verdict.notice()
            withContext(NonCancellable) {
                runCatching { conversations.addNoticeMessage(conversationId, incompleteNotice) }
            }
            // journal 写 "partial"（不是 completed）：半成品必须可识别、可续跑。
            com.mobileagent.agent.RunJournalStore.finish(appContext, conversationId, runTag, "partial")
            emitEvent(
                AgentEvent.RunIncomplete(
                    message = incompleteNotice,
                    planOpen = verdict.planOpen,
                    todoOpen = verdict.todoOpen,
                    missingAcceptance = verdict.missingStrongAcceptance,
                ),
            )
            return
        }
        com.mobileagent.agent.RunJournalStore.finish(appContext, conversationId, runTag, "completed")
        emitEvent(AgentEvent.RunCompleted(finalText))
    }

    /**
     * 工具批次执行（原 `run()` flow lambda 工具执行块整体搬出，2026-10-31；只搬代码，行为不变）：
     * 并行/串行判定、路线闸门与审批、流式工具事件转发、目标进程闪退自动取证、
     * 以及"取消/异常时给未完成的 tool_call 回一条结果"的 finally 收尾。
     *
     * 参数说明：`saveToolResult` / `targetPkg` / `pidOf` 仍是 run() 里的本地函数（它们捕获
     * 本轮步级状态），以显式回调传入，避免把 20+ 个可变变量再穿一遍参数。
     */
    private suspend fun executeToolBatch(
        conversationId: Long,
        step: Int,
        assistantMsgId: Long,
        runTag: String,
        workspacePath: String?,
        calls: List<com.mobileagent.llm.LlmToolCall>,
        screenshotQueue: java.util.concurrent.ConcurrentLinkedQueue<Pair<String, String>>,
        messages: ArrayList<LlmMessage>,
        respondedCalls: MutableSet<String>,
        targetPkg: (String, String) -> String?,
        pidOf: (String) -> Int?,
        crashWatch: CrashWatchState,
        saveToolResult: suspend (com.mobileagent.llm.LlmToolCall, Boolean, String, Long) -> Unit,
        emitEvent: suspend (AgentEvent) -> Unit,
        gates: RunGateCounters,
    ) {
        // 批次 C v1（2026-11-16）：把这一批工具记进逆向流程状态（纯函数，无副作用）。
        gates.reverseFlow = ReverseFlowGate.recordAll(gates.reverseFlow, calls.map { it.name })
        // 工具逐个执行。执行放在独立协程（flow builder 内没有 launch 作用域），
        // 其流式输出/事件先入 Channel，由本 flow 协程统一 emit——
        // 跨协程直接 emit 会违反 Flow 并发约束（IllegalStateException 闪退）。
        // 2026-10-31 协作式停止：工具批次边界——模型刚给出调用、还没开始执行时检查；
        // 命中则走取消收尾（下面 finally 会给未执行的 tool_call 回一条"未完成"，历史仍合法）。
        StopBoundary.throwIfRequested(conversationId)
        var replanning = false
        try {
            // 2026-10-27 整改（P0-5）：并行判定从"只读白名单"放宽为"冲突检测"。
            // 旧实现只要混入 1 个 run_shell 就整批退回串行，等于没有并行；
            // 新实现允许：只读工具任意组合、写不同文件的 write/edit、互不相同的只读探测命令。
            val readOnlyBatch = calls.takeIf { calls ->
                ToolParallel.canParallelize(calls) &&
                    !replanning &&
                    !guidance.hasPending(conversationId) &&
                    // 2026-11-07 工具流水线 P1.1：工具显式声明"独占"（concurrencySafe=false）时
                    // 不允许进并行批；null=未知，仍由 ToolParallel 的冲突检测决定（过渡期默认，行为不变）。
                    calls.none { toolRegistry.concurrencySafeFor(it.name) == false }
            }
            if (readOnlyBatch != null) {
                readOnlyBatch.forEach { call ->
                    emitEvent(AgentEvent.ToolStarted(step, call.id, call.name, call.arguments))
                }
                // 2026-11-07 DSH 工具流水线 P1.1：并行批交给 ToolExecutor（并发上限 4 + 声明式超时 +
                // 恰好一次结算/取消上抛）。事件仍由本 flow 协程按输入顺序 emit——跨协程直接 emit
                // 会违反 Flow 并发约束；串行分支（下面）保持原样（路线闸门/审批/引导中断都在里面）。
                val outcomes = com.mobileagent.tools.pipeline.ToolExecutor.runBatch(
                    calls = readOnlyBatch,
                    concurrency = com.mobileagent.tools.pipeline.ToolExecutor.DEFAULT_CONCURRENCY,
                    timeoutOf = { name -> toolRegistry.timeoutMsFor(name) },
                    execute = { call ->
                        try {
                            withContext(
                                Dispatchers.IO +
                                    com.mobileagent.tools.RunContextHolder.coroutineContext(
                                        conversationId,
                                        assistantMsgId,
                                        runTag,
                                    ) +
                                    com.mobileagent.tools.WorkspaceHolder.coroutineContext(workspacePath),
                            ) {
                                toolRegistry.execute(call.name, call.arguments)
                            }
                        } catch (ce: CancellationException) {
                            // 取消必须继续上抛：用户点停止时并行批要一起停，不能变成"工具执行异常"。
                            throw ce
                        } catch (t: Throwable) {
                            // 面向用户不暴露内部异常类名/堆栈（商业化：拆包可见即资产泄露）；
                            // 真实原因只进 logcat，执行器会把结果转成友好错误文案。
                            android.util.Log.e("KAI", "tool failed: " + call.name, t)
                            throw t
                        }
                    },
                )
                outcomes.forEach { outcome ->
                    currentCoroutineContext().ensureActive()
                    val call = outcome.call
                    val r = outcome.result
                    RouteGate.noteToolCall(conversationId, call.name, r.ok)
                    runCatching {
                        com.mobileagent.util.AuditLog.record(
                            context = appContext,
                            toolName = call.name,
                            argumentsJson = call.arguments,
                            ok = r.ok,
                            resultPreview = r.output,
                            elapsedMs = outcome.elapsedMs,
                            conversationId = conversationId,
                        )
                    }
                    saveToolResult(call, r.ok, r.output, outcome.elapsedMs)
                    emitEvent(
                        AgentEvent.ToolFinished(
                            step = step,
                            callId = call.id,
                            ok = r.ok,
                            outputPreview = r.output.take(400),
                            elapsedMs = outcome.elapsedMs,
                        ),
                    )
                }
            } else {
            for (call in calls) {
                currentCoroutineContext().ensureActive()
                // 2026-10-31 协作式停止：每个工具调用前检查一次——停止后不再启动新工具。
                StopBoundary.throwIfRequested(conversationId)
                if (replanning || guidance.hasPending(conversationId)) {
                    replanning = true
                    val note = "[未执行：用户补充了新要求，等待重新规划]"
                    saveToolResult(call, false, note, 0L)
                    emitEvent(AgentEvent.ToolFinished(step, call.id, false, note, 0L))
                    continue
                }
                val toolEvents = Channel<AgentEvent>(Channel.UNLIMITED)
                var toolResult: com.mobileagent.tools.ToolResult? = null
                var toolError: Throwable? = null
                val toolScope = CoroutineScope(SupervisorJob(currentCoroutineContext()[Job]) + Dispatchers.IO)
                var toolJob: Job? = null
                try {
                    toolJob = toolScope.launch(
                        com.mobileagent.tools.RunContextHolder.coroutineContext(conversationId, assistantMsgId, runTag) +
                            com.mobileagent.tools.WorkspaceHolder.coroutineContext(workspacePath),
                    ) {
                        try {
                            toolEvents.trySend(
                                AgentEvent.ToolStarted(step, call.id, call.name, call.arguments),
                            )
                            val startedAt = System.nanoTime()
                            // 路线闸门：昂贵动作（装环境/下载/改系统）在用户确认方案前不执行。
                            // 返回的是给模型的停车指令，不是普通错误——下一步它应调用 confirm_route。
                            val gateMsg = RouteGate.blockReason(conversationId, call.name, call.arguments)
                            val r: com.mobileagent.tools.ToolResult = if (gateMsg != null) {
                                toolEvents.trySend(
                                    AgentEvent.RunNotice("路线闸门：已拦截一次未确认的昂贵操作，等待你确认方案"),
                                )
                                com.mobileagent.tools.ToolResult.error(gateMsg)
                            } else {
                                approvalGate.resetWait(conversationId)
                                // 归属上下文：工具内部（检查点/子代理审计）靠它知道
                                // "这次调用属于哪个会话的哪条消息"
                                // 2026-11-19：子代理/团队长任务的实时进度透传到状态行——
                                // 真实用户投诉"卡在调用工具 10 分钟无动静"（过程只在折叠的
                                // 工具卡里，状态行只显示工具名）。5 秒节流防刷屏。
                                var lastSubagentStageAt = 0L
                                toolRegistry.execute(call.name, call.arguments) { chunk ->
                                    toolEvents.trySend(AgentEvent.ToolOutput(callId = call.id, chunk = chunk))
                                    if (call.name == "spawn_agent" || call.name == "spawn_agents") {
                                        val now = android.os.SystemClock.elapsedRealtime()
                                        if (now - lastSubagentStageAt > 5_000L) {
                                            lastSubagentStageAt = now
                                            chunk.lineSequence().lastOrNull { it.isNotBlank() }
                                                ?.take(50)
                                                // 走 toolEvents 通道转发（本层拿不到 flow 的 emit）：
                                                // 消费端会把 Stage 事件原样发到 UI 状态行。
                                                ?.let { toolEvents.trySend(AgentEvent.Stage(it)) }
                                        }
                                    }
                                }
                            }
                            // 记录本轮是否用过联网工具（confirm_route 的"先调研再定方案"闸门用）；
                            // ok 用于网络全失败时自动判定离线（复审 P0-4②）。
                            RouteGate.noteToolCall(conversationId, call.name, r.ok)
                            toolResult = r
                            val elapsed = ((System.nanoTime() - startedAt) / 1_000_000 - approvalGate.lastWaitMs(conversationId)).coerceAtLeast(0L)
                            // 审计：每个工具调用留一条账（独立于会话，删会话也查得到）。
                            // 出过事（面具被停用却查不到执行过什么），所以这层必须有。
                            runCatching {
                                com.mobileagent.util.AuditLog.record(
                                    context = appContext,
                                    toolName = call.name,
                                    argumentsJson = call.arguments,
                                    ok = r.ok,
                                    resultPreview = r.output,
                                    elapsedMs = elapsed,
                                    conversationId = conversationId,
                                )
                            }
                            saveToolResult(call, r.ok, r.output, elapsed)
                            toolEvents.trySend(
                                AgentEvent.ToolFinished(
                                    step = step,
                                    callId = call.id,
                                    ok = r.ok,
                                    // 子代理的过程记录要留在工具卡里给用户看，不压成 400 字
                                    outputPreview = r.output.take(
                                        if (call.name.startsWith("spawn_agent")) 3_000 else 400,
                                    ),
                                    elapsedMs = elapsed,
                                ),
                            )
                            if (call.name == "todo_write" && r.ok) {
                                parseTodos(call.arguments)?.let {
                                    toolEvents.trySend(AgentEvent.TodoUpdated(it))
                                }
                            } else if (call.name == "plan" && r.ok) {
                                // 2026-11-02 用户反馈：模型改用 plan 工具后，界面任务清单卡片不出现了
                                // （卡片此前只认 todo_write）。把持久化计划图映射成清单发给 UI。
                                emitPlanAsTodos(conversationId, toolEvents)
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            toolError = t
                        } finally {
                            toolEvents.close()
                        }
                    }
                    // A job cancelled before its first dispatch never enters finally.
                    toolJob.invokeOnCompletion { toolEvents.close() }
                    // 「引导」= 用户插话：正在跑的工具立刻中断，让这一步尽快结束，
                    // 下一步模型就能看到那句话（任务继续、上下文不重置）。
                    val guidedAbort = java.util.concurrent.atomic.AtomicBoolean(false)
                    val guidanceMonitor = toolScope.launch {
                        while (isActive && toolJob.isActive) {
                            delay(100)
                            if (toolJob.isActive && guidance.hasPending(conversationId)) {
                                guidedAbort.set(true)
                                toolJob?.cancel()
                                break
                            }
                            // 2026-11-01 停止安全点（审计 P2，DEVLOG 第三十四轮遗留）：
                            // 工具执行期间原本没有安全点，点停止只能等 15s watchdog 硬取消。
                            // 这里轮询到停止请求就取消当前工具（只中断、不在这里抛取消）：
                            // 未返回结果由 toolResult 空值兜底落一条失败结果（历史配对仍完整），
                            // 批次结束/下一步开始时的 StopBoundary.throwIfRequested 统一走取消收尾。
                            if (toolJob.isActive && StopBoundary.isRequested(conversationId)) {
                                toolJob?.cancel()
                                break
                            }
                        }
                    }
                    // 本协程顺序消费工具事件（唯一的 emit 者）
                    for (ev in toolEvents) {
                        emitEvent(ev)
                    }
                    toolJob.join()
                    guidanceMonitor.cancelAndJoin()
                    // 转发这一轮产生的截图事件（由本 flow 协程 emit，避免跨协程发射）
                    while (true) {
                        val shot = screenshotQueue.poll() ?: break
                        emitEvent(AgentEvent.ScreenshotTaken(shot.first, shot.second))
                    }
                    if (guidedAbort.get()) {
                        replanning = true
                        // 被引导中断：必须给这个 tool_call 一条回应，否则下一次请求会因为
                        // "tool_call 没有对应结果" 被判非法
                        val note = "[已被用户引导中断]"
                        if (call.id !in respondedCalls) {
                            saveToolResult(call, false, note, 0L)
                            emitEvent(
                                AgentEvent.ToolFinished(
                                    step = step,
                                    callId = call.id,
                                    ok = false,
                                    outputPreview = note,
                                    elapsedMs = 0L,
                                ),
                            )
                        }
                    } else {
                        toolError?.let {
                            android.util.Log.e("KAI", "tool failed: " + call.name, it)
                            val note = "工具执行异常，本步已中止。可以点「继续」重试，或换个方式。"
                            saveToolResult(call, false, note, 0L)
                            emitEvent(AgentEvent.ToolFinished(step, call.id, false, note, 0L))
                            throw it
                        }
                        // 2026-11-01 审计 P1：工具内部若抛 CancellationException（如子代理超时、
                        // 某些工具自带的 withTimeout），toolResult 会为空。旧实现 checkNotNull
                        // 直接把整轮任务打成失败并直出英文 "Required value was null."。
                        // 现在按"该工具没返回结果"处理：落一条失败结果、继续本步，不炸掉整轮。
                        val completed = toolResult
                        if (completed == null) {
                            val note = "工具执行被中断，没有返回结果（可能超时或被取消）。本步继续；必要时重试或换一种方式。"
                            saveToolResult(call, false, note, 0L)
                            emitEvent(AgentEvent.ToolFinished(step, call.id, false, note, 0L))
                        } else {
                        // 目标包跟踪 + 闪退自动取证（只做一次，避免刷屏）
                        targetPkg(call.name, call.arguments)?.let { pkg ->
                            crashWatch.watchedPkg = pkg
                            if (pidOf(pkg) != null) crashWatch.watchedRunning = true
                        }
                        crashWatch.watchedPkg?.let { pkg ->
                            if (!crashWatch.crashCaptured && crashWatch.watchedRunning && call.name != "crash_report") {
                                val pid = pidOf(pkg)
                                if (pid == null) {
                                    crashWatch.crashCaptured = true
                                    // runNonCritical：这里的工具调用可能挂起；失败可以忽略，
                                    // 但取消异常必须上抛（见 runNonCritical 的注释）。
                                    val report = runNonCritical {
                                        toolRegistry.execute("crash_report", "{\"package\":\"" + pkg + "\"}").output
                                    } ?: "crash_report 调用失败"
                                    emitEvent(AgentEvent.RunNotice("目标 " + pkg + " 进程消失，已自动抓崩溃取证"))
                                    messages.add(
                                        LlmMessage(
                                            Role.USER,
                                            "自动崩溃取证（目标进程已消失）：\n" + report.take(16000),
                                        ),
                                    )
                                } else {
                                    crashWatch.watchedRunning = true
                                }
                            }
                        }
                        }
                        }
                } finally {
                    withContext(NonCancellable) {
                        // 2026-10-27 真机事故：用户点停止后卡 445s+。
                        // 原因是某些工具（OkHttp 阻塞下载/WebView 渲染）不响应协程取消，
                        // 旧代码 cancelAndJoin() 在 NonCancellable 里无限等它。
                        // 现在最多等 8 秒，等不到就放行收尾；失控的 IO 线程由工具自身
                        // 的 Call.cancel()/超时兜底，不能把整个停止流程拖死。
                        val toolJobRoot = toolScope.coroutineContext[Job]
                        toolJobRoot?.cancel()
                        withTimeoutOrNull(8_000) { toolJobRoot?.join() }
                    }
                }
            }
            }
        } finally {
            // Preserve completed tool work across cancellation and keep provider
            // history valid even when the remaining calls were never started.
            for (call in calls) {
                if (call.id !in respondedCalls) {
                    saveToolResult(call, false, "[任务已结束，此工具未完成；继续前请检查实际状态]", 0L)
                }
            }
        }
    }

    fun run(
        conversationId: Long,
        userText: String,
        invokedSkills: List<SkillEntity> = emptyList(),
    ): Flow<AgentEvent> = flow {
        // 每轮任务重置「缺权限弹窗」的同类去重（同类只提示一次）
        com.mobileagent.service.PermissionRequestNotice.beginRun()
        // 2026-10-31 协作式停止：进入主循环前先检查一次——用户在"等并发槽位/排队"期间
        // 点了停止时，任务不应该再跑起来（旧实现靠硬取消，现在先走协作式路径）。
        StopBoundary.throwIfRequested(conversationId)
        // 多 Key / 多渠道：按用户设置的渠道顺序展开成「渠道 × 每把 Key」的路线，
        // 当前用第 1 条；失败时 KeyFailoverSession 决定换哪条（粘住、只有失败才切）。
        val routes = settings.failoverRoutes()
        if (routes.isEmpty()) {
            emit(AgentEvent.RunFailed("还没有配置 AI 服务，无法执行任务。请先到「我的 → 模型与渠道」配置供应商和 API Key。"))
            return@flow
        }
        var config = routes.first().config
        val appSettings = settings.settings.first()
        val failover = if (routes.size > 1) {
            com.mobileagent.llm.KeyFailoverSession(routes.map { it.slotId })
        } else {
            null
        }
        // 执行深度（内部名 AgentLevel）：任务开始解析一次，整轮冻结（中途改设置不影响正在跑的任务）。
        // 档位只改变代码机制的严格度/预算/工具暴露，不改变模型接口本身。
        // 话题级优先：每个话题记住自己的档位（老话题没记录时回退全局默认）。
        val levelConversation = runNonCritical { conversations.getConversation(conversationId) }
        val storedLevel = AgentLevels.resolveForConversation(
            levelConversation?.agentLevel,
            appSettings.agentLevel,
        )
        // 2026-11-07 用户拍板：除云同步外全部免费 —— 档位不再需要会员判定/降级/提示。
        // 保留 membershipActive=true 传给旧签名（SystemPrompt 的 membershipActive 参数不再拦能力目录）。
        val membershipActive = true
        val requestedLevel = storedLevel
        // 自动档在 resolve() 内按任务选域（日常/开发/逆向），之后整轮固定。
        var agentSpec = AgentLevels.resolve(requestedLevel, userText)
        // 有界逆向任务（模板/脚本/示例）：从第一行起就走硬收口（2026-11-08）。
        val boundedReverse = agentSpec.effective == AgentLevel.REVERSE && AgentLevels.isBoundedScriptTask(userText)
        // 纯问候/闲聊：不加载技能全文、不加载工具 schema、不注入领域提示（2026-11-08 P0 固定开销）。
        val chitchat = AgentLevels.isChitchatTask(userText)
        // 纯文本任务（翻译/解释/改写）：同样不暴露工具、不路由技能（2026-11-08 P0）。
        val noToolChat = AgentLevels.isNoToolChatTask(userText)
        // 纯询问（2026-11-10 真机投诉）：只问“能不能/支持吗”，没让动手 —— 不暴露工具、不做计划。
        val consultOnly = AgentLevels.isCapabilityQuestion(userText)
        // 按任务裁剪重工具 schema（2026-11-08 P0：复杂任务每步 ~27k，其中大量是没用的工具描述）。
        val taskHiddenTools = com.mobileagent.agent.ToolScopePolicy.hiddenFor(agentSpec.effective, userText)
        // 工具层能力门禁：把"本轮真实档位"告诉工具层（use_tools/ToolRegistry 拒绝子代理越权）。
        com.mobileagent.tools.AgentRunLevelHolder.set(conversationId, agentSpec.effective)
        // 2026-11-07 四档重设计：自动档只在开跑时选一次（日常/开发/逆向），不做运行中跨档切换。
        // 本轮支持的推理档位（开发/逆向档"榨干"要提升，但不能给不支持的端点发非法值）。
        val declaredEfforts = runCatching {
            settings.modelCache(appSettings.providerId)
                ?.models?.firstOrNull { it.id == config.model }?.supportedEfforts.orEmpty()
        }.getOrDefault(emptyList())
        val supportedEfforts =
            com.mobileagent.llm.ModelCapabilities.effortsFor(config.model, declaredEfforts)
        // 2026-11-05 真机：自动档遇到"有界单文件/小工具"时，低推理远快于高推理
        //（计算器 27.1s/73.7k vs 专家 110s/600k+）。自动档本来就是"让客户端按任务选"，
        // 这里选执行强度与档位一致；用户显式选日常/开发/逆向时不动其推理设置。
        if (agentSpec.autoPicked && agentSpec.effective == AgentLevel.DAILY &&
            AgentLevels.hasSmallScopeIntent(userText) && supportedEfforts.contains(com.mobileagent.llm.ReasoningEffort.LOW)
        ) {
            config = config.copy(effort = com.mobileagent.llm.ReasoningEffort.LOW)
            // 2026-11-19 无档位化收口：不再播报"日常档+低推理/可切开发/逆向"——档位是内部概念，
            // 用户侧没有档位设置，模型/播报提"切换档位"只会造成困惑（真机截图实锤）。
        }
        // 把"本轮实际用哪档"作为运行态事件发给界面（常驻显示，不只靠一闪而过的状态行）。
        emit(AgentEvent.LevelResolved(requestedLevel, agentSpec.effective, escalated = false))
        // 2026-10-28 用户明确：执行档位是"用流程放大模型能力"，**不能去降模型的推理强度**
        //（否则等于卖掉模型本身的实力，没意义）。所以日常档不再改 effort，
        // 只靠"少计划/少验证/少绕路"的流程来提速；用户的推理强度设置在所有档位都原样生效。
        // 开发/逆向档的"榨干"是**升**到至少 HIGH（2026-10-27 用户拍板），方向相反、保留。
        if (agentSpec.effective == AgentLevel.DEVELOP || agentSpec.effective == AgentLevel.REVERSE) {
            val boosted = AgentLevels.deepenEffort(config.effort, supportedEfforts)
            if (boosted != config.effort) {
                config = config.copy(effort = boosted)
            }
            emit(
                AgentEvent.RunNotice(
                    if (agentSpec.effective == AgentLevel.REVERSE) {
                        "逆向档：已开放逆向工具组并提高推理强度；先取证→假设→实验→证据链，再下结论"
                    } else {
                        "开发档：已开放开发工具组并提高推理强度；先做最小可运行版本，再验证交付"
                    },
                ),
            )
        }
        // 后台进程收尾：本轮任务的唯一标记，随 run_shell 环境变量下发给子进程
        val runTag = com.mobileagent.execution.BackgroundCleanup.newTag()
        // 断点续跑：任务开始先落一份 running 日志；每一步更新；完成/失败/取消时收口。
        com.mobileagent.agent.RunJournalStore.begin(
            appContext,
            conversationId,
            runTag,
            userText,
            requestedLevel = requestedLevel.id,
            effectiveLevel = agentSpec.effective.id,
        )
        // 任务级检查点：本轮开始建清单（记录本轮开始前的最后一条消息 id，
        // 供"只回滚对话"时保留用户那条、删掉本轮产生的回复/工具消息）
        runCatching {
            com.mobileagent.checkpoint.RunCheckpointStore.begin(
                context = appContext,
                conversationId = conversationId,
                runId = runTag,
                lastMessageIdBefore = conversations.lastMessageId(conversationId),
                userText = userText,
            )
        }
        // 「模型能不能看屏幕」：官方 /models 声明优先（input_modalities 含 image），
        // 没声明就按模型名启发式兜底；再叠加用户开关。两者都满足才让截图进上下文。
        val canSeeScreen = appSettings.screenVisionEnabled && runCatching {
            // 官方声明优先：从该供应商的模型缓存里找当前模型，读它的 input_modalities
            val declared = settings.modelCache(appSettings.providerId)
                ?.models?.firstOrNull { it.id == config.model }?.inputModalities.orEmpty()
            com.mobileagent.llm.ModelCapabilities.supportsVision(config.model, declared)
        }.getOrDefault(false)
        val conversation = conversations.getConversation(conversationId)
        val mode = ChatMode.fromId(conversation?.mode)
        // 2026-11-02 计划/目标模式改造：把本轮生效模式告诉工具层（计划模式写操作硬拒绝）。
        runCatching { com.mobileagent.tools.RunModeHolder.set(conversationId, mode) }
        // 失败/未验收收尾的结构化总结要用的进度快照：catch 块在 try 之外，
        // 所以提前声明（纯局部变量，不影响主流程）。
        var lastText: String? = null
        /** 最后一步「无工具调用」时模型自己的正文；为空=只思考没回答（2026-11-06 A/B 修复）。 */
        var finalNoToolText: String? = null
        var stepsRun = 0
        try {
            // 死循环刹车：每轮任务开始时清零——跨轮不算重复（用户可能就是让再跑一次同样的命令）
            com.mobileagent.agent.DoomLoopState.reset(conversationId)
            // 路线闸门：每轮任务开始时重置（昂贵动作前必须先让用户确认方案）
            RouteGate.begin(conversationId, userText)
            // 2026-10-27 整改（P1-1）：扩展工具组按轮次重置——新任务回到核心 20 个，
            // 避免上一轮启用的逆向/构建工具污染这一轮（也顺带保住 prompt 前缀稳定）。
            com.mobileagent.tools.ToolScopeState.begin(conversationId)
            val contextWindow = settings.effectiveContextWindow()

            // 磁盘是真理来源：任务开始前把技能与 MCP 文件夹各扫一遍。
            // 这样「下载一个技能/MCP 丢进对应文件夹」当次任务就生效，
            // Agent 完全不需要（也不允许）为了安装去 dump_screen + 点 App 自己的设置页。
            runNonCritical { skills.syncFromDisk() }
            runNonCritical { toolRegistry.syncMcpFromDisk() }
            // 截图落盘后立刻记成一条图片消息：用户能直接看到"现在屏幕长什么样"这个证据
            // （模型自己看不到图，所以这是给用户看的；模型只拿到路径与尺寸）
            // 注：回调在工具协程里执行，不能直接 emit（Flow 并发约束），所以先入队、由本 flow 协程转发
            val screenshotQueue = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, String>>()
            toolRegistry.onScreenshot(conversationId) { path, caption ->
                conversations.addImageMessage(conversationId, path, caption.takeIf { it.isNotBlank() })
                screenshotQueue.add(path to caption)
            }
            val enabledSkills = skills.listEnabledFresh()
            /**
             * 收口/闸门计数器 + 证据闸门要求（2026-10-31 拆分：从 flow lambda 的局部 var 收进对象）。
             * 收进对象后「无工具调用收口决策」才能抽成私有方法（afterNoToolCalls），
             * 语义与拆分前逐字段等价（同一轮任务内可变，重建上下文时 evidenceInstruction 会被重新注入）。
             */
            val gates = RunGateCounters()

            // ────────────────────────────────────────────────────────────────
            // 2026-10-27 整改（P0-1）：删除「复用确认」闸门。
            // 旧实现三个硬伤：① 用户说"重做"仍会被问"沿用还是重做"（repeatWord 独立触发，
            // 语义反转）；② PriorWorkDetector 用 3~6 字 n-gram 匹配，任意重合即命中，误报率高；
            // ③ questionGate.ask 无超时，不点卡片任务永远停住。
            // 替代：notes/ 与 shortcuts/ 目录作为「运行时事实」注入提示词，模型需要时自己 read_file。
            // ────────────────────────────────────────────────────────────────

            // ────────────────────────────────────────────────────────────────
            // 2026-10-27 整改（P0-2）：删除「需求理解」这次额外大模型调用。
            // 实测：18 次调用共 83 秒、首 token 前中位白等 4.2 秒，用的还是主模型；
            // 且该调用不落库、无法衡量价值。改为纯规则路由：SkillRouter 命中就注入全文，
            // 没命中就让模型自己 use_skill —— 不额外花一次往返。
            // ────────────────────────────────────────────────────────────────
            val routedSkills = if (invokedSkills.isEmpty() && !chitchat && !noToolChat && !consultOnly) {
                // 2026-11-07 第二轮：按模式领域路由（逆向/.开发模式优先加载本领域技能并兜底）。
            SkillRouter.routeForMode(
                agentSpec.effective,
                userText,
                enabledSkills,
                // 2026-11-08 P0 上下文瘦身：逆向模式默认只注入 1 个领域技能（之前 2 个，~12k 字符）。
                limit = if (agentSpec.effective == AgentLevel.REVERSE) 1 else 3,
            )
            } else {
                emptyList()
            }

            // A5（2026-11-10）：把等待时的"正在思考"换成可感知的阶段明细。
            // 只发状态文案，不改耗时/业务逻辑；咨询模式不加载技能，跳过。
            if (!chitchat && !noToolChat) emit(AgentEvent.Stage("已读取技能…"))

            // ---- 随步骤变化的状态：必须先声明，下面的局部函数要引用它们 ----
            /** 服务端每步实测的输入 token：比本地估算准，用它作为压缩的触发依据 */
            val flowUsages = ArrayList<Int>()
            /** 任务级指标（2026-11-08 P0）：输出 token 累计，收尾写 RunJournal（toolCalls 复用下方累计变量）。 */
            var outputTokensTotal = 0
            /**
             * 上下文压力累计（DSH TokenMeter 接线）：真实 usage 锚点 + 之后新增内容的启发式增量。
             * 只给界面显示"预计下一次"参考值，不参与压缩/发送门禁（门禁见 ContextBudget）。
             */
            val contextPressure = com.mobileagent.agent.token.ContextPressureTracker()
            /** 成本提示的累计水位：超过阈值才提示一次（不中断任务，见 COST_NOTICE_TOKENS） */
            var lastCostNoticeAt = 0
            var history = conversations.toLlmMessages(
                conversationId,
                contextWindow = contextWindow,
                visionEnabled = canSeeScreen,
            )
            var systemPrompt = ""
            var lastCompactedSize = 0
            /** 开局因"窗口变小"已主动压缩过一次：本次 rebuild 不再重复压（省一次模型调用）。 */
            var preCompactedThisRun = false
            val flowFlags = RunFlowFlags()
            /** 上次压缩的时间戳：避免同一个任务里反复压缩 */
            var lastCompactedAt = conversation?.updatedAt ?: 0L
            /** 本轮检查点清单里已见过的文件改动条数（接入 EvidenceGate，见 toolMadeFileChanges）。 */
            var checkpointEntryCount = 0

            // 这两项在整轮任务里是稳定的，先取好，重建提示词时就不用再挂起
            val mcpCatalog = runNonCritical { toolRegistry.mcpCatalog() } ?: emptyList()
            val currentDeviceInfo = deviceInfo()
            // prompt cache 策略（Wave2-A，审计 P1-4）：当前时间在**一轮任务开始时取一次**、整轮复用。
            // 旧实现每步重新格式化（分钟级），跨分钟就改写 system 前缀 → 之后整段会话历史
            // 都无法命中 Anthropic cache_control / DeepSeek / OpenAI 的前缀缓存（缓存读约 0.1x 价）。
            val runTimestamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date())
            // 同类"易变但一轮内其实不变"的运行时事实也在这里冻结一次（少一次磁盘/系统查询，
            // 也让 system 前缀逐字节稳定；真正会随步骤变化的内容不进 system）。
            val linuxEnvInstalled = com.mobileagent.execution.LinuxEnv.isReady(appContext)
            // 云端规则同样整轮冻结：心跳可能在任务中途把新提示词写进缓存，
            // 若每步重读，system 会突变 → 本任务已建立的缓存全部作废，且模型行为自相矛盾。
            val pluginPromptBlocks = runCatching { pluginRepository.promptBlocks() }.getOrDefault(emptyList())
        val cloudBaseRules = contentSync.promptBaseRules()
            val cloudExtraRules = contentSync.promptExtraRules()
            // 工作区级项目指令（KAI.md / AGENTS.md / CLAUDE.md）：桌面端 CLAUDE.md 的对应物，
            // 任务开始读一次（磁盘文件不会中途变），整轮复用
            val workspaceInstructions = SystemPrompt.loadWorkspaceInstructions(conversation?.workspacePath)
            // 快捷路径（P2-12）：任务开始扫一遍 files/shortcuts/，清单注入提示词
            val shortcuts = runNonCritical { shortcutStore.list() } ?: emptyList()
            // 2026-11-07 P1.2 prompt cache：记忆/长期记忆也整轮冻结（以前每次重建都重新读盘，
            // 任务中途用户改记忆文件、或 remember_preference 写盘，会让 system 中途突变 →
            // Anthropic system cache_control 整块作废）。任务开始读一次，本轮内新写入的记忆下一轮生效。
            // 2026-11-12 记忆中心：三处记忆先合并去重，再按**本轮任务**检索，
            // 只把相关条目 + 少量最近条目放进预算（替代"按文件顺序整体截断"）。
            // 仍然是任务开始读一次、整轮冻结，prompt cache 前缀稳定。
            val runMemoryPicked = if (appSettings.memoryEnabled) {
                runNonCritical {
                    val all = com.mobileagent.memory.MemoryHub.read(appContext, experience)
                    com.mobileagent.memory.MemoryHub.retrieve(all, userText)
                } ?: emptyList()
            } else {
                emptyList()
            }
            val runExperience = com.mobileagent.memory.MemoryHub.asExperience(runMemoryPicked)
            val runLongTermMemory = com.mobileagent.memory.MemoryHub.asLongTermText(runMemoryPicked)
            val runLongTermMemoryPath =
                com.mobileagent.memory.LongTermMemory.pathForModel(appContext)
            // 工具按任务域裁剪（token 主杠杆）：任务开始算一次、整轮冻结——稳定请求前缀保 prompt cache。
            // 只藏"专用包装工具"，基础工具（run_shell 等）永远在；被藏的若被模型显式点名仍会照常执行，
            // 所以藏错也不会卡死任务，只是少省一点 token。
            val domainHiddenTools = com.mobileagent.tools.ToolDomains.hiddenFor(userText)

            /** 组装系统提示词（P1.2：只放稳定/每轮冻结事实；易变事实走消息尾部快照）。 */
            fun buildSystemPrompt(): String = run {
                // 防御：安装包不带规则文本，云端提示词没加载成功时不允许开跑
                val built = SystemPrompt.build(
                mcpCatalog = mcpCatalog,
                deviceInfo = currentDeviceInfo,
                skills = enabledSkills,
                invokedSkills = invokedSkills,
                routedSkills = routedSkills,
                customInstructions = appSettings.customInstructions,
                workspacePath = conversation?.workspacePath,
                homePath = com.mobileagent.data.repo.KaiHome.sessionPath(appContext, conversationId),
                workspaceInstructions = workspaceInstructions,
                mode = mode,
                agentLevelFact = agentSpec.factLine,
            agentLevel = agentSpec.effective,
                // 2026-11-01 单一口径：子代理是否真的在 tools 里（能力目录/能力边界都按它输出）。
                // 自动档中途升专家不开放子代理，提示词必须同步，否则模型被告知有能力却调不到。
                subagentUsable = AgentLevels.subagentToolsExposed(agentSpec.effective),
                // 2026-10-28 会员：非会员不把子代理组写进能力目录（与工具暴露同一口径）
                membershipActive = membershipActive,
                // 记忆在这里注入：**只在用户开了这个开关时**。
                // 关着的时候连读都不读——不占上下文、也不给人"它在偷偷记我"的感觉。
                // 2026-11-07：值已在任务开始时冻结（runExperience），不再每步读盘 → system 逐字节稳定。
                experience = runExperience,
                memoryEnabled = appSettings.memoryEnabled,
                canSeeScreen = canSeeScreen,
                // 用户发来的图片在对话里（不是磁盘文件）——实测模型会去磁盘找，补一条运行时事实。
                userImagesPresent = history.messages.any { it.imagesBase64.isNotEmpty() },
                shortcuts = shortcuts,
                linuxEnvInstalled = linuxEnvInstalled,
                // 云端完整提示词（v3：安装包不带规则文本；没拉到时门禁会拦住，这里是第二道防线）
                cloudBaseRules = cloudBaseRules,
                cloudExtraRules = cloudExtraRules,
                // 长期记忆（MEMORY.md）：只在用户打开「记忆」开关时读取/注入（值已整轮冻结）
                longTermMemory = runLongTermMemory,
                longTermMemoryPath = runLongTermMemoryPath,
                // 用户原话=最高约束（防跑偏），领域提示按本轮任务注入。
                // 2026-10 审计发现：这两个参数生产环境从未传过，功能实际是死的（单测自传参数所以一直绿）。
                currentTask = userText,
                domainHint = if (chitchat || noToolChat || consultOnly) null else com.mobileagent.agent.DomainRouter.hintFor(userText)?.text,
                plugins = pluginPromptBlocks,
                // 2026-11-10 用户拍板：构建/编译类任务优先云端。开关状态必须作为运行时事实注入，
                // 否则模型看不到"云端已开"，首轮容易先走本机 setup（联网装整套 SDK）。
                cloudBuildEnabled = appSettings.cloudBuildEnabled && toolRegistry.cloudBuildAllowed(),
                // 注：P1.2 起"历史省略/当前时间"不再进 system（改为消息尾部运行时快照），
                // system 因此在本轮任务内逐字节稳定，prompt cache 前缀不受裁剪影响。
                )
                // 2026-10-30 用户要求：完全同意（YOLO）模式下不要再问"是否执行"。
                // 云端 base_rules 有「删除/覆盖/格式化/卸载…先确认一次」的通则，模型会照做；
                // 这里用**运行时事实**覆盖它（用户已开启完整权限，确认动作反而打断任务）。
                // 2026-11-04：正文上云（`system.runtime.approval`）；本地只留极短中性兜底。
                // 门禁强制力在 ApprovalGate / CommandRisk 代码，不在文案。
                val finalPrompt = if (appSettings.approvalMode == com.mobileagent.tools.ApprovalMode.YOLO) {
                    built + "\n\n## 审批模式（运行时事实，优先于云端通则）\n" +
                        CloudText.text(
                            "system.runtime.approval",
                            "当前=完全同意：已授权本地操作，直接执行；只有对象/路径/参数不明时才提问；不可逆操作完成后在汇报里说明。",
                        )
                } else {
                    built
                }
                // 2026-11-04：正文上云（`system.runtime.verify_channel`），本地只留短兜底。
                val verifyFact = if (appSettings.backgroundAppVerify) {
                    "\n\n## 验收方式（运行时事实）\n" +
                        CloudText.text(
                            "system.runtime.verify_channel",
                            "后台虚拟屏验收已开启：验证自己做出来的 App/游戏优先用 android_build(mode=verify) 或 backdisplay_*，不要用 open_app/前台截图把 KAI 切走。",
                        )
                } else {
                    ""
                }
                val finalPrompt2 = finalPrompt + verifyFact
                check(finalPrompt2.isNotBlank()) { "配置未就绪：请联网获取后重试" }
                finalPrompt2
            }

            /**
             * 压缩历史。**阻塞式**：摘要写完才返回，所以压缩期间任务只是等，不会被切断
             * （用户明确要求：压缩完要继续跑，不能像断线一样结束）。
             * @return 是否真的压缩成功
             */
            suspend fun compactNow(
                reason: String = "ratio",
                usedTokens: Int? = null,
                thresholdTokens: Int? = null,
            ): Boolean {
                val estimate = compactor.estimateTokens(conversationId)
                val used = usedTokens ?: estimate
                val threshold = thresholdTokens
                    ?: com.mobileagent.agent.ContextBudget.thresholdTokens(
                        contextWindow,
                        agentSpec.compactRatio,
                        overflow = false,
                    )
                emit(AgentEvent.CompactionStarted(estimate, used, threshold, contextWindow, reason))
                val result = compactor.compact(conversationId)
                result.fold(
                    onSuccess = { emit(AgentEvent.CompactionDone(it.summarisedCount, it.summaryPreview)) },
                    onFailure = { emit(AgentEvent.CompactionFailed(it.message ?: "压缩失败")) },
                )
                if (result.isSuccess) lastCompactedAt = System.currentTimeMillis()
                if (result.isSuccess) {
                    // 压缩后旧 usage 已不代表当前上下文（历史换成摘要+尾窗）：
                    // 作废锚点并立即上报 null 投影，界面改用压缩后的估算，不会停在压缩前的 100%。
                    contextPressure.onCompacted()
                    emitContextPressure({ ev -> emit(ev) }, contextPressure, contextWindow)
                }
                return result.isSuccess
            }

            /**
             * 重建「系统提示词 + 历史」，并在额度不够时压缩。
             *
             * 为什么不能只在任务开始时压一次：长任务跑几十步，上下文是**边跑边长**的，
             * 开局检查一次等于没管中段。所以每次重建都重新估算、按需压缩。
             *
             * @param observedPromptTokens 服务端上一轮实际报的输入 token（比本地估算准）；
             *                             传一个很大的值 = 强制压缩（请求已经因为超限被拒时用）。
             */
            suspend fun rebuildMessages(observedPromptTokens: Int? = null): ArrayList<LlmMessage> {
                history = conversations.toLlmMessages(
                    conversationId,
                    contextWindow = contextWindow,
                    // 模型能看图时，把最近一张截图附上——它才看得见自己改的界面
                    visionEnabled = canSeeScreen,
                )
                systemPrompt = buildSystemPrompt()
                // 2026-11-07 P1.2：易变事实（历史省略条数 / 当前时间）**不再进 system**，
                // 改作为消息尾部的运行时上下文快照（user-role；只进请求、不落库、UI 不可见）。
                // 原因：Anthropic 的 cache_control 断点是整块 system，一行"历史省略"变化就会把
                // 整块 system 缓存打冷；放到消息尾部后 system 在整轮任务内逐字节稳定
                // （DSH PromptContext 同思路，见 docs/DESIGN-PROMPT-SEGMENTS.md）。
                fun runtimeSnapshotText(): String? = com.mobileagent.agent.prompt.RuntimeContextSnapshot.render(
                    com.mobileagent.agent.prompt.RuntimeContextFacts(
                        droppedCount = history.droppedCount,
                        currentTime = runTimestamp,
                        // 2026-11-19 防遗忘（用户实机反馈"还没压缩就开始忘记上面的内容"）：
                        // 历史按预算从最早裁起，任务目标/todo/计划随过程一起消失——现在每步
                        // 重注入尾部（业界 Claude Code todo / SCAN 同思路），裁掉的只是过程。
                        currentTask = userText.trim().take(200).takeIf { it.isNotBlank() },
                        todoLines = todoStore.forConversation(conversationId)
                            .filter { !it.isDone }
                            .take(15)
                            .map { item ->
                                val mark = if (item.isInProgress) "▶" else "·"
                                "$mark ${item.text.take(80)}"
                            },
                        planLines = runCatching {
                            com.mobileagent.agent.PlanStore.load(appContext, conversationId)
                        }.getOrNull()
                            ?.steps
                            ?.filter { it.status != com.mobileagent.agent.PlanStore.STATUS_DONE && it.status != com.mobileagent.agent.PlanStore.STATUS_FAILED }
                            ?.take(12)
                            ?.mapIndexed { i, s -> "${i + 1}. [${s.status}] ${s.title.take(80)}" }
                            ?: emptyList(),
                        // P1.3 步2：上次被杀/中断的团队任务 → 作为"易变事实"提示模型可续跑
                        // （放快照而不是 system：它在一轮内可能从有到无，放 system 会打掉缓存前缀）。
                        unfinishedWorkflow = if (conversationId != null) {
                            runCatching {
                                com.mobileagent.agent.workflow.WorkflowJournalStore
                                    .unfinishedNotice(appContext, conversationId)
                            }.getOrNull()
                        } else {
                            null
                        },
                    ),
                )
                suspend fun estimateRequestTokens(): Int {
                    // 本地估算必须与"实发请求"口径一致：历史 + system + 工具 schema + 图片 + 尾部快照。
                    val historyTokens = com.mobileagent.util.TokenEstimator.estimateMessages(history.messages)
                    val systemTokens = com.mobileagent.util.TokenEstimator.estimate(systemPrompt)
                    val snapshotTokens = runtimeSnapshotText()?.let {
                        com.mobileagent.util.TokenEstimator.estimate(it) + ESTIMATE_PER_MESSAGE_OVERHEAD
                    } ?: 0
                    return historyTokens + systemTokens + estimateToolSchemaTokens(conversationId) + snapshotTokens
                }
                // 2026-11-05（用户反馈两个 bug）：判断口径必须与界面圆环一致。
                // 圆环显示的是「上次请求实际用量」（服务端 tokenizer 的准确值），旧实现判断压缩时只看
                // 本地估算；估算偏低时就会出现"圆环已经 80% 却不压缩"。现在取两者较大值：
                // - 有服务端实测值（且未被压缩作废）→ 不会比它更乐观，也就不会漏压缩；
                // - 本地估算覆盖"上次请求之后新增的历史/变了窗口"。
                // 压缩之后 `freshLastPromptTokens` 返回 null（旧值已不代表当前上下文），不会反复压。
                val used = observedPromptTokens ?: run {
                    val persistedFresh = runCatching {
                        conversations.freshLastPromptTokens(conversationId)
                    }.getOrNull() ?: 0
                    maxOf(estimateRequestTokens(), persistedFresh)
                }
                // 2026-11-02 用户拍板：压缩线 = **当前生效窗口 × 70%**（各档 compactRatio=0.70）。
                // 2026-11-03 修复：上一次压缩的基线必须是“压缩后体积”；旧实现存的是压缩前体积，
                // 第一次 80% 压缩后要涨到 96% 才允许再压，用户会看到圆环 80% 一直不压。
                //
                // 2026-11-05：溢出标记是**一次性**的。旧实现置 true 后整轮不清零，之后每次重建
                // 都绕过"压缩后增长 1.2 倍"的门槛强制重压（摘要被反复重写、白烧模型调用）。
                val overflowDue = flowFlags.contextOverflow
                flowFlags.contextOverflow = false
                val compacted = if (overflowDue) {
                    appSettings.autoCompact && compactNow("overflow")
                } else {
                    com.mobileagent.agent.ContextBudget.shouldAutoCompact(
                        usedTokens = used,
                        contextWindow = contextWindow,
                        ratio = agentSpec.compactRatio,
                        autoCompact = appSettings.autoCompact,
                        lastCompactedSize = lastCompactedSize,
                    ) && !preCompactedThisRun && compactNow(
                        reason = "ratio",
                        usedTokens = used,
                        thresholdTokens = com.mobileagent.agent.ContextBudget.thresholdTokens(
                            contextWindow,
                            agentSpec.compactRatio,
                            overflow = false,
                        ),
                    )
                }
                // 2026-11-04（审计 P1-2）：开局预压缩只允许挡**本次** rebuild；
                // 之后恢复常规 70% 压缩线，否则长任务会一路涨到上游 400 才兜底。
                if (preCompactedThisRun) preCompactedThisRun = false
                if (compacted) {
                    history = conversations.toLlmMessages(
                        conversationId,
                        contextWindow = contextWindow,
                        visionEnabled = canSeeScreen,
                    )
                    systemPrompt = buildSystemPrompt()
                }
                val estimateAfter = estimateRequestTokens()
                lastCompactedSize = when {
                    compacted -> estimateAfter
                    // 溢出压缩失败：下次必须立刻重试，不能被旧基线挡住
                    overflowDue -> 0
                    else -> com.mobileagent.agent.ContextBudget.nextCompactionBaseline(
                        compacted = false,
                        usedBefore = used,
                        estimateAfter = estimateAfter,
                    )
                }
                return ArrayList<LlmMessage>(history.messages.size + 3).apply {
                    add(LlmMessage(Role.SYSTEM, systemPrompt))
                    addAll(history.messages)
                    // 证据闸门要求也必须在重建后保留：以前只加在内存 messages 里，
                    // 用户插话/压缩触发 rebuildMessages 后这条要求就丢了（审计 P2-8）。
                    gates.evidenceInstruction?.let { add(LlmMessage(Role.USER, it)) }
                    gates.planFirstInstruction?.let { add(LlmMessage(Role.USER, it)) }
                    // P1.2：运行时上下文快照放**最后**（易变事实只影响请求尾部，稳定前缀照常命中缓存）。
                    runtimeSnapshotText()?.let { add(LlmMessage(Role.USER, it)) }
                }
            }

            // 2026-11-04（用户反馈）：换到窗口更小的供应商/模型时，历史会被裁掉——模型只看最近一段，
            // 用户感知"失忆"。主流 Agent（Claude Code / Aider 等）的做法是**先压缩成摘要，再正常回复**；
            // 这里对齐：整段历史放不进当前窗口（droppedCount>0）→ 开局先压缩一次，再发首个请求。
            // 压缩失败时退回"裁剪 + 明确提示"，绝不阻塞任务（云端/模型不可用时仍能继续）。
            // 2026-11-04（审计 P1-6）：原先用 RunNotice 发提示，但 RunCoordinator 把它丢弃了 → 用户看不到。
            // 这里改为写入持久 NOTICE 消息（聊天里可见；不进模型上下文）。
            if (com.mobileagent.agent.ContextBudget.shouldPreCompactDroppedHistory(
                    history.droppedCount,
                    appSettings.autoCompact,
                )
            ) {
                val windowLabel = if (contextWindow > 0) "约 ${contextWindow / 1000}k" else "未知"
                val compacted = runCatching { compactNow("precompact") }.getOrDefault(false)
                if (compacted) {
                    preCompactedThisRun = true
                    lastCompactedSize = 0 // rebuild 会用压缩后的真实体量重算基线
                    runCatching {
                        conversations.addNoticeMessage(
                            conversationId,
                            "当前模型窗口 $windowLabel，放不下完整历史：已先把旧对话压缩成摘要，再继续回复。",
                        )
                    }
                } else {
                    runCatching {
                        conversations.addNoticeMessage(
                            conversationId,
                            "当前模型窗口 $windowLabel：本轮已按窗口裁剪 ${history.droppedCount} 条历史；" +
                                "更早内容仍在本机聊天记录里，需要更完整的记忆请切回大窗口模型。",
                        )
                    }
                }
            }
            // 2026-11-03（用户反馈“圆环 80% 还不压缩”）：任务开局也按 70% 线检查一次。
            // 旧实现开局直接拼请求：若上一轮结束时已超线，这一轮的**首个请求**仍会带着超限历史发出去；
            // 单步任务跑完就结束，压缩永远不会触发。现在开局先 rebuild（内部按真实估算决定是否压缩）。
            var messages = rebuildMessages(null)

            /**
             * 自动档中途升/降档后，同步系统提示词里的执行深度事实。
             * 不改的话模型会同时看到"自动→标准"的 system 事实和多出来的子代理工具，
             * 行为自相矛盾（2026-10-27 复核确认的 bug）。只重建 system，不动历史。
             */
            fun syncAgentLevelFact() {
                val rebuilt = buildSystemPrompt()
                if (messages.isNotEmpty() &&
                    messages[0].role == com.mobileagent.llm.Role.SYSTEM
                ) {
                    messages[0] = LlmMessage(com.mobileagent.llm.Role.SYSTEM, rebuilt)
                } else {
                    messages.add(0, LlmMessage(com.mobileagent.llm.Role.SYSTEM, rebuilt))
                }
                systemPrompt = rebuilt
            }

            // 2026-11-07 四档：开发/逆向档在任务开头给模型一条"先拆并行单元"的运行时提示；用不用由模型决定。
            if (AgentLevels.subagentToolsExposed(agentSpec.effective)) {
                // 2026-10-28：话术正文搬云端（agent.parallel_start），本地只留短兜底。
                val parallelHint = CloudText.text(
                    "agent.parallel_start",
                    "【并行判断】若任务有 ≥2 个独立调研点，先派 spawn_agents 并行并写清验收标准。",
                )
                val tail = messages.lastOrNull()
                if (tail != null && tail.role == com.mobileagent.llm.Role.USER && !tail.content.isNullOrBlank()) {
                    messages[messages.size - 1] = tail.copy(content = tail.content + "\n\n" + parallelHint)
                } else {
                    messages.add(LlmMessage(Role.USER, parallelHint))
                }
            }

            // 证据闸门：记录本轮改动/验证情况；收尾时缺证据会打回一次
            var evidence = EvidenceGate.State()
            // UI/网页类任务：验收闸门要求"截图/结构 diff"，光读文件不算看过效果
            val uiTask = listOf(
                "网页", "页面", "前端", "界面", "样式", "网站", "截图", "设计稿", "组件", "ui", "UI", "H5", "小程序",
            ).any { userText.contains(it, ignoreCase = true) }
            // 崩溃自动监控：记录本次任务打开过的目标包；进程消失 → 自动 crash_report 取证
            // （2026-10-31 收进对象，供抽出的 executeToolBatch 跨步共享）
            val crashWatch = CrashWatchState()
            fun pidOf(pkg: String): Int? {
                // 包名来自模型生成的工具参数：拼进 `su -c "... pidof $pkg"` 前必须校验，
                // 否则 `com.x; rm -rf /data/adb` 会被 root shell 执行（真机审计发现的注入）。
                if (!com.mobileagent.util.PackageNames.isSafe(pkg)) return null
                return runCatching {
                    val p = ProcessBuilder("su", "-c", "pidof " + pkg).redirectErrorStream(true).start()
                    val out = p.inputStream.bufferedReader().readText().trim()
                    p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)
                    out.split(" ").firstOrNull()?.trim()?.toIntOrNull()
                }.getOrNull()
            }
            fun targetPkg(name: String, args: String): String? {
                if (name == "open_app") {
                    Regex("\"package\"\\s*:\\s*\"([^\"]+)\"").find(args)?.groupValues?.getOrNull(1)
                        ?.takeIf { com.mobileagent.util.PackageNames.isSafe(it) }
                        ?.let { return it }
                }
                if (name == "run_shell") {
                    Regex("""[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+){2,}""").findAll(args)
                        .map { it.value }
                        .firstOrNull { it != "com.KAI.ai" && !it.startsWith("android.") && !it.startsWith("com.android.") && !it.startsWith("java.") }
                        ?.let { return it }
                }
                return null
            }


            // 单次任务步数不设上限（用户要求）。只留一个用户不可见的安全阀：
            // 每跑满 SAFETY_NOTICE_STEP 步提示一次，任务继续、不中断。
            var step = 1
            /** 自动档中途升档用：累计的只读调研类工具调用数（web/读文件/列目录/搜索）。 */
            var researchToolCallsTotal = 0
            /** 自动档中途升档用：累计的所有工具调用数（开发/构建任务常以 run_shell 为主）。 */
            var toolCallsTotal = 0
            /** 工具参数非法/被截断导致的重发次数（最多提醒一次，连续两次就收尾，别再烧钱）。 */
            var toolArgRepairs = 0
            /** 收口软提醒是否已发过（只发一次，不因长任务反复打断）。 */
            var convergenceNudged = false
            /** 本轮实际执行模式（自动档显示"自动→开发"），收尾写进 NOTICE，历史里能回看。 */
            var levelTrail = agentSpec.effective.label
            /** 已经提醒过模型"要不要派子代理"（只提醒一次）。 */
            var subagentNudged = false
            var spawnCallsTotal = 0
            /** 连续工具失败数（成功一次清零）：用于"失败自动重规划"。 */
            var consecutiveToolFailures = 0
            var replanNudged = false
            var verifierCallsTotal = 0

            // 这些逻辑放本地 suspend 函数里，而不是全塞进 flow 的 invokeSuspend：
            // 主 lambda 本来就在 JVM 64KB 方法上限附近，再内联会直接 "Method too large"。
            val emitEvent: suspend (AgentEvent) -> Unit = { emit(it) }

            /**
             * 自动档中途领域升级（2026-11-07 第二轮）：只升不降、单向 日常→开发→逆向。
             * 放本地 suspend 函数里，避免 flow lambda 的 invokeSuspend 超过 JVM 64KB。
             */
            suspend fun maybeUpgradeAutoDomain(
                stepNo: Int,
                calls: List<com.mobileagent.llm.LlmToolCall>,
                fullText: String,
            ) {
                if (requestedLevel != AgentLevel.AUTO) return
                val current = agentSpec.effective
                val next = com.mobileagent.agent.mode.AutoDomainEscalation.next(
                    current = current,
                    userText = userText,
                    toolNames = calls.map { it.name },
                    toolArgs = calls.joinToString(" ") { it.arguments },
                    assistantText = fullText,
                ) ?: return
                agentSpec = AgentLevels.spec(AgentLevel.AUTO, next)
                com.mobileagent.tools.AgentRunLevelHolder.set(conversationId, next)
                levelTrail += "→" + next.label
                emitEvent(AgentEvent.LevelResolved(AgentLevel.AUTO, next, escalated = true))
                emitEvent(AgentEvent.RunNotice("自动档中途升级：" + current.label + " → " + next.label + "（第 " + stepNo + " 步发现更专业的领域需求）"))
                messages.add(
                    LlmMessage(
                        Role.USER,
                        "【客户端·自动升档】任务已进入「" + next.label + "」领域，本轮从现在起按该模式的能力包执行。\n" +
                            com.mobileagent.agent.mode.ModeCapabilityPacks.promptFor(next),
                    ),
                )
            }

            while (true) {
                stepsRun = step
                // 2026-10-31 协作式停止：步骤边界先检查（用户在上一工具执行/生成结束时点了停止）。
                StopBoundary.throwIfRequested(conversationId)
                // 代码工作流（git 等）：有工作区、或自动/专家档时自动启用，避免模型还要 use_tools。
                val hasWorkspace = !conversation?.workspacePath.isNullOrBlank()
                // 一步准备（guidance 插话 / 按需压缩重建 / 工具组与工具清单）：
                // 2026-10-31 从 flow lambda 整体搬进 prepareStepTools（只搬代码，行为不变）。
                val tooling = prepareStepTools(
                    conversationId = conversationId,
                    step = step,
                    messagesIn = messages,
                    appSettings = appSettings,
                    agentSpec = agentSpec,
                    requestedLevel = requestedLevel,
                    userText = userText,
                    contextWindow = contextWindow,
                    lastPrompt = flowUsages.lastOrNull(),
                    hasWorkspace = hasWorkspace,
                    domainHiddenTools = domainHiddenTools,
                    smallScope = AgentLevels.hasSmallScopeIntent(userText),
                    boundedReverse = boundedReverse,
                    chitchat = chitchat,
                    noToolChat = noToolChat,
                    consultOnly = consultOnly,
                    taskHiddenTools = taskHiddenTools,
                    totalPromptTokens = flowUsages.sum(),
                    projectedNextPrompt = contextPressure.snapshot(contextWindow).projectedTokens ?: flowUsages.lastOrNull() ?: 0,
                    gates = gates,
                    rebuild = { observed -> rebuildMessages(observed) },
                )
                if (tooling.stageClosed) gates.stageClosed = true
                if (tooling.stageClosed) {
                    emit(AgentEvent.RunNotice("阶段预算已到：本轮先交付阶段成果，回复「继续」可接着做下一阶段"))
                }
                messages = tooling.messages
                val toolDefs = tooling.toolDefs
                // A5：工具清单就绪（这是首步/每步真正要发给模型的那批 schema）。
                emit(AgentEvent.Stage(if (toolDefs.isEmpty()) "准备应答…" else "已准备工具…"))
                // 硬预算已取消（用户 2026-10-27："不要限制步数"）：工具永远照常提供。

                // 2026-10-31 协作式停止：进入下一步生成前检查
                //（用户在上一工具批次结束 / 上一步收口时点了停止）。
                StopBoundary.throwIfRequested(conversationId)
                // A5：真正进入模型请求（首 token 前），状态行显示"模型响应中…"。
                emit(AgentEvent.Stage("模型响应中…"))
                // 单步流式生成（视觉渠道切换 / 静默重连 / 超限重试 / 多 Key 故障转移 / 半截落库）：
                // 2026-10-31 从 flow lambda 整体搬进 streamOneTurn（只搬代码，行为不变）。
                val llmStartedAt = System.currentTimeMillis()
                val turn = streamOneTurn(
                    conversationId = conversationId,
                    step = step,
                    configIn = config,
                    messagesIn = messages,
                    toolDefs = toolDefs,
                    routes = routes,
                    failover = failover,
                    lastText = lastText,
                    contextWindow = contextWindow,
                    flowFlags = flowFlags,
                    emitEvent = emitEvent,
                    rebuild = { observed -> rebuildMessages(observed) },
                )
                if (turn is StreamTurn.Aborted) return@flow
                val done = turn as StreamTurn.Done
                config = done.config
                messages = done.messages
                val result = done.completed

                // ---- 工具结果回灌的公共设施（本地函数必须在使用前声明）----
                val respondedCalls = HashSet<String>()
                /** 本步已回灌的工具结果字符数（聚合预算，见 boundToolOutput）。 */
                var stepToolChars = 0

                /** 文件工具执行后对比本轮检查点清单：有新增条目 = 真实文件变化（接入 EvidenceGate）。 */
                suspend fun toolMadeFileChanges(toolName: String): Boolean {
                    if (toolName !in FILE_MUTATING_TOOLS) return false
                    val manifest = withContext(Dispatchers.IO) {
                        runCatching {
                            com.mobileagent.checkpoint.RunCheckpointStore.latest(appContext, conversationId)
                        }.getOrNull()
                    } ?: return false
                    if (manifest.runId != runTag) return false
                    val count = manifest.entries.size
                    val changed = count > checkpointEntryCount
                    checkpointEntryCount = maxOf(checkpointEntryCount, count)
                    return changed
                }

                /**
                 * 工具结果超限处理（Wave2-A，审计 P2-3 / 复审 P1-3）：
                 * 单条超上限、或本步聚合预算用尽时，把**全文**写到 **App 私有目录**
                 * `files/session-outputs/conv-<id>/`，回灌"路径 + 首尾摘要"。
                 *
                 * 为什么不再是 /sdcard：旧实现把工具全文明文落到共享存储（run_shell as_root 读到的
                 * 其它 App 私有数据、环境变量里的 Key 都会进 txt），任何有存储权限的 App/备份都能读；
                 * 现在改为 filesDir（模型仍可 read_file 读回，P0-8 敏感判定对本 App 私有目录放行）。
                 * 保留策略：每会话最多 [MAX_TOOL_OUTPUT_FILES] 个、超过 [TOOL_OUTPUT_RETENTION_MS] 的删除。
                 */
                suspend fun boundToolOutput(call: com.mobileagent.llm.LlmToolCall, output: String): String {
                    val slice = toolOutputSlice(stepToolChars, agentSpec.stepToolBudgetChars)
                    // 2026-11-08 P0：按工具类型再封顶，避免大输出把弱模型带偏（全文仍可 read_file 读回）。
                    val allowed = com.mobileagent.agent.ToolOutputPolicy.allowed(
                        call.name,
                        maxOf(slice, agentSpec.toolSliceChars),
                    )
                    if (output.length <= allowed) return output
                    val spillPath = withContext(Dispatchers.IO) {
                        runCatching {
                            val scoreDir = java.io.File(appContext.filesDir, "session-outputs")
                            val dir = java.io.File(scoreDir, "conv-" + conversationId).apply { mkdirs() }
                            val safeName = ("s" + step + "-" + call.name + "-" + call.id)
                                .replace(Regex("[^A-Za-z0-9_.-]"), "_")
                                .take(80)
                            val file = java.io.File(dir, safeName + "-" + System.nanoTime() + ".txt")
                            file.writeText(output.take(SPILL_MAX_CHARS))
                            // 保留策略：顺手清理（每会话最多 N 个 + 7 天过期），不额外起任务。
                            runCatching { pruneToolOutputs(dir) }
                            file.absolutePath
                        }.getOrNull()
                    }
                    val head = (allowed * 2 / 3).coerceAtLeast(1)
                    val tail = (allowed / 3).coerceAtLeast(1)
                    return if (spillPath != null) {
                        val overCap = output.length - SPILL_MAX_CHARS
                        com.mobileagent.util.headTailClip(output, head, tail) +
                            com.mobileagent.util.oversizeNote(
                                spillPath,
                                minOf(output.length, SPILL_MAX_CHARS),
                            ) +
                            if (overCap > 0) "（另有 $overCap 字符超过单次落盘上限未保存）\n" else ""
                    } else {
                        // 落盘失败（磁盘满/无权限）：至少保证首尾都在，并明确告知截断
                        com.mobileagent.util.headTailClip(output, head, tail) +
                            "\n……[输出过长（" + output.length + " 字符），已截断：落盘失败，可缩小命令输出范围后重试]……\n"
                    }
                }

                /**
                 * 记录一步的用量 + 成本软提示。
                 *
                 * 为什么抽成函数：这段原本内联在 flow 循环里，占了 invokeSuspend 一大块字节码，
                 * 加上验收闸门后直接撞 JVM 64KB 上限（Method too large）。抽出来后
                 * 调用点只剩一行，给后续功能留出余量。
                 */
                suspend fun recordStepUsage(
                    promptTokens: Int?,
                    completionTokens: Int?,
                    cachedTokens: Int?,
                ) {
                    if (promptTokens == null) return
                    outputTokensTotal += completionTokens ?: 0
                    flowUsages.add(promptTokens)
                    // 成本安全阀（软）：累计输入 token 每超过一个阈值提示一次，**不中断任务**。
                    val totalPrompt = flowUsages.sum()
                    if (totalPrompt >= COST_NOTICE_TOKENS &&
                        totalPrompt - lastCostNoticeAt >= COST_NOTICE_TOKENS
                    ) {
                        lastCostNoticeAt = totalPrompt
                        emitEvent(
                            AgentEvent.RunNotice(
                                "已累计约 " + (totalPrompt / 1000) + "K 输入 tokens；" +
                                    "任务继续，可随时停止或换快速档。",
                            ),
                        )
                    }
                    emitEvent(
                        AgentEvent.ContextUsage(promptTokens, completionTokens, contextWindow, cachedTokens),
                    )
                    // DSH TokenMeter 接线：这次 usage 是新的真值锚点，之后的新增从 0 开始累计；
                    // 立刻上报一次投影（此时 projected = pressure），界面随后随工具结果增长。
                    contextPressure.onUsage(
                        promptTokens = promptTokens,
                        completionTokens = completionTokens ?: 0,
                        cachedTokens = cachedTokens ?: 0,
                    )
                    emitContextPressure(emitEvent, contextPressure, contextWindow)
                }

                suspend fun saveToolResult(call: com.mobileagent.llm.LlmToolCall, ok: Boolean, output: String, elapsedMs: Long) {
                    withContext(NonCancellable) {
                        if (call.id !in respondedCalls) {
                            // 2026-11-08 P1：工具失败按类型给"换路建议"（每类每轮一次，避免原路重试）。
                            if (!ok) {
                                val kind = com.mobileagent.agent.ToolFailureAdvisor.classify(call.name, output)
                                val advice = com.mobileagent.agent.ToolFailureAdvisor.advice(kind, call.name)
                                if (advice != null && gates.failureAdviceKeys.add(kind.name)) {
                                    messages.add(LlmMessage(Role.USER, advice))
                                }
                            }
                            // 昂贵动作「事后提示」：10-27 把路线闸门从硬拦截降级成事后说明，
                            // 但 RouteGate.postNotice() 当时没接进回灌链路 → 装环境/克隆/装包
                            // 这类动作既不拦也不提示。这里统一补上（文案走云端 gate.heavy_notice）。
                            // 注意：DoomLoop 的 resultHash 仍用**原始 output**（见下），
                            // 不能让提示语参与 hash，否则同一动作的 hash 会随提示变化而失效。
                            val outputForModel = RouteGate.withNotice(
                                conversationId, call.name, call.arguments, output, ok,
                            )
                            val bounded = boundToolOutput(call, outputForModel)
                            stepToolChars += bounded.length
                            conversations.addToolMessage(conversationId, call.id, call.name, ok, bounded, elapsedMs)
                            messages.add(LlmMessage(Role.TOOL, bounded, toolCallId = call.id, toolName = call.name))
                            // TokenMeter 接线：回灌的工具结果是下一次请求的增量（启发式估算，只用于展示压力）。
                            contextPressure.addText(bounded)
                            respondedCalls.add(call.id)
                            if (ok) consecutiveToolFailures = 0 else consecutiveToolFailures++
                            // 零参状态工具按"结果 hash 是否变化"刹车（不再按调用次数误杀 dump_screen）。
                            // 复审 P2：hash 用**落盘前原始输出**——回灌版里含
                            // tool-outputs/<name>-<nanoTime>.txt 的随机文件名，会让 hash 每次都变（fail-open）。
                            val resultHash = com.mobileagent.agent.DoomLoopTracker.resultHash(ok, output)
                            com.mobileagent.agent.DoomLoopState.recordResult(
                                conversationId,
                                call.name,
                                resultHash,
                            )
                            // 2026-10-30 修复（接线 bug）：**无论 ok 都要喂给闸门**。
                            // EvidenceGate 内部对 `accept_check` 先于 `if (!ok) return state` 处理失败分支
                            // （见 EvidenceGate.kt 的 acceptCheckFailure 注释）；但这里过去写成 `if (ok)`，
                            // 导致失败分支永远不可达 → accept_check 失败不会打回、任务"验收没过也能收尾"。
                            // 其它工具失败时 EvidenceGate 原样返回状态，所以不改变既有行为。
                            evidence = EvidenceGate.onTool(
                                evidence, call.name, call.arguments, ok, step,
                                fileChanged = ok && toolMadeFileChanges(call.name),
                                output = output,
                            )
                            // 2026-11-10：把 todo / cloud_env 的运行时事实记进本轮闸门（供完成判定）。
                            if (ok && call.name == "todo_write") {
                                val updatedTodos = parseTodos(call.arguments)
                                if (updatedTodos != null) {
                                    gates.todoRemovedOpen =
                                        RunCompletionGate.removedOpenTodos(gates.todoItems, updatedTodos)
                                    gates.todoDeleteConfirmed =
                                        Regex("\"confirm_delete\"\\s*:\\s*true").containsMatchIn(call.arguments)
                                    if (gates.todoDeleteConfirmed) gates.todoRemovedOpen = emptyList()
                                    gates.todoItems = updatedTodos
                                    gates.todoTouched = true
                                }
                            }
                            // 只要本 run 尝试过 cloud_env 就不再重复注入（失败也算已调用）。
                            if (call.name == "cloud_env") gates.cloudEnvCalled = true
                        }
                    }
                }

                if (result == null) {
                    val msg = noModelDataSummary(lastText, step)
                    conversations.addErrorMessage(conversationId, msg)
                    emit(AgentEvent.RunFailed(msg))
                    return@flow
                }

                // A clean EOF without text, thinking, or tool calls is not a successful
                // model turn. Some proxies return HTTP 200 and close an empty SSE stream;
                // treating that as Completed creates a blank assistant message and loses
                // the retry/resume signal.
                if (result.fullText.isBlank() && result.fullThinking.isNullOrBlank() && done.thinkingFallback.isEmpty() && result.toolCalls.isEmpty()) {
                    val msg = emptyStreamSummary(lastText, step)
                    conversations.addErrorMessage(conversationId, msg)
                    emit(AgentEvent.RunFailed(msg))
                    return@flow
                }

                val assistantText = com.mobileagent.util.ToolMarkupSanitizer.strip(result.fullText)
                if (assistantText.isNotBlank()) lastText = assistantText
                val thinking = result.fullThinking
                    ?: done.thinkingFallback.takeIf { it.isNotEmpty() }
                val llmElapsedMs = System.currentTimeMillis() - llmStartedAt
                // 记下这条助手消息的 id：工具执行时经 RunContextHolder 带上它，
                // write_file/edit_file 的检查点才能归属到「哪一步发起的覆盖」
                val assistantMsgId = conversations.addAssistantMessage(
                    conversationId = conversationId,
                    text = assistantText,
                    toolCalls = result.toolCalls,
                    promptTokens = result.promptTokens,
                    completionTokens = result.completionTokens,
                    thinking = thinking,
                    cachedTokens = result.cachedTokens,
                    modelId = config.model,
                    elapsedMs = llmElapsedMs,
                    // Anthropic thinking 块（含 signature）原样落库，下一步必须回传
                    providerState = result.providerState,
                )
                recordStepUsage(result.promptTokens, result.completionTokens, result.cachedTokens)
                messages.add(
                    LlmMessage(
                        Role.ASSISTANT,
                        assistantText.ifBlank { null },
                        toolCalls = result.toolCalls,
                        providerState = result.providerState,
                    ),
                )
                // TokenMeter 接线：本步助手正文 + 工具调用参数都会进入下一次请求，计入增量。
                contextPressure.addText(assistantText)
                result.toolCalls.forEach { call -> contextPressure.addText(call.arguments) }

                // ---- 协议健壮性（Wave2-A，审计 P1-2/P1-3）----
                // 工具参数不是合法 JSON（输出被长度上限截断、或格式坏了）时**绝不能执行**：
                // 执行坏参数会得到"参数不对"的假失败，甚至用空参数干了别的事。
                // 这里逐个回灌明确错误让模型重发（每个 tool_call 都必须有结果，否则下一次请求非法）；
                // 同一轮任务只提醒一次，连续两次仍坏就收尾，避免无意义烧钱。
                val truncatedWithCalls =
                    isTruncatedFinishReason(result.finishReason) && result.toolCalls.isNotEmpty()
                val invalidArgs = result.toolCalls.filterNot { isValidToolArguments(it.arguments) }
                if (truncatedWithCalls || invalidArgs.isNotEmpty()) {
                    toolArgRepairs += 1
                    val note = if (truncatedWithCalls) {
                        "上一步输出被长度上限截断（finish_reason=${result.finishReason}），这次工具调用**没有执行**。" +
                            "请从断点继续重新输出完整调用：参数必须是合法 JSON；内容长就分段/精简后再调用。"
                    } else {
                        "工具参数不是合法 JSON（可能被截断或引号转义坏了），这次调用**没有执行**。" +
                            "请重新完整输出这次调用，参数必须是合法 JSON。"
                    }
                    for (call in result.toolCalls) {
                        saveToolResult(call, false, note, 0L)
                        emit(AgentEvent.ToolFinished(step, call.id, false, note, 0L))
                    }
                    if (toolArgRepairs > 1) {
                        val msg = buildStructuredSummary(
                            title = "本轮未完成",
                            lastText = lastText,
                            steps = step,
                            problem = "模型连续两轮输出的工具参数不合法（被截断 / JSON 错误），已停止执行以免产生误操作。",
                            nextStep = "点「继续」重试，或把需求拆小一点；持续出现说明该渠道的输出上限偏低，换输出更长的模型。",
                        )
                        conversations.addErrorMessage(conversationId, msg)
                        emit(AgentEvent.RunFailed(msg))
                        return@flow
                    }
                    emit(AgentEvent.RunNotice("工具参数异常，已要求模型重新输出（本次没有执行）"))
                    messages.add(
                        LlmMessage(
                            Role.USER,
                            "（客户端提示：上一步工具参数无效，未执行。请重新完整输出该工具调用，参数必须是合法 JSON。）",
                        ),
                    )
                    step++
                    continue
                }

                // 本步没有工具调用 → 收口决策（截断续写 / 专家 verifier / 计划图 / 证据闸门）：
                // 2026-10-31 从 flow lambda 整体搬进 afterNoToolCalls（只搬代码，行为不变）。
                if (result.toolCalls.isEmpty()) {
                    finalNoToolText = assistantText
                    val decision = afterNoToolCalls(
                        step = step,
                        finishReason = result.finishReason,
                        assistantText = assistantText,
                        messages = messages,
                        evidence = evidence,
                        agentSpec = agentSpec,
                        subagentUsable = AgentLevels.subagentToolsExposed(agentSpec.effective),
                        canSeeScreen = canSeeScreen,
                        uiTask = uiTask,
                        gates = gates,
                        verifierCallsTotal = verifierCallsTotal,
                        mode = mode,
                        emitEvent = emitEvent,
                        conversationId = conversationId,
                    )
                    if (decision == AfterNoToolCalls.ContinueLoopOnNewChannel) {
                        // 拒绝消化器第②层执行点：强制切下一条渠道（KeyFailoverSession 决定路线，
                        // 自动跳过已尝试/冷却中的路线）；切换后本轮 2 次重写机会已重置。
                        val switched = failover?.switchToAllowed(routes.indices.toSet())
                        if (switched != null) {
                            config = routes[switched].config
                            emit(
                                AgentEvent.RunNotice(
                                    "已切换到 " + routes[switched].label + "（" + routes[switched].model + "）重试",
                                ),
                            )
                            step++
                            continue
                        }
                        // 单渠道/无路可切：如实告知，按本轮答复收尾（走 FinishRun 同路径，不假装成功）。
                        emit(
                            AgentEvent.RunNotice(
                                com.mobileagent.agent.mode.RefusalGuard.exhaustedNotice(),
                            ),
                        )
                    }
                    if (decision != AfterNoToolCalls.ContinueLoop) {
                        // 计划模式：把计划交给 UI 等用户确认（不自动开始执行）。
                        emitPlanReadyIfNeeded(mode, conversationId) { ev -> emit(ev) }
                        // 2026-11-08：无工具收尾路径也要落指标——否则"问答类/最后一步"任务
                        // 的 RunJournal 永远是 0 token（真机 hi 任务实测踩到）。
                        com.mobileagent.agent.RunJournalStore.update(
                            appContext,
                            conversationId,
                            runTag,
                            step,
                            assistantText,
                            toolCalls = toolCallsTotal,
                            promptTokens = flowUsages.sum().toLong(),
                            completionTokens = outputTokensTotal.toLong(),
                        )
                        emit(AgentEvent.StepFinished(step))
                        break
                    }
                    step++
                    continue
                }

                // 工具批次执行（并行/串行、路线闸门/审批、流式事件、失败与取消收尾）：
                // 2026-10-31 从 flow lambda 整体搬进 executeToolBatch（只搬代码，行为不变）。
                executeToolBatch(
                    conversationId = conversationId,
                    step = step,
                    assistantMsgId = assistantMsgId,
                    runTag = runTag,
                    workspacePath = conversation?.workspacePath,
                    calls = result.toolCalls,
                    screenshotQueue = screenshotQueue,
                    messages = messages,
                    crashWatch = crashWatch,
                    respondedCalls = respondedCalls,
                    targetPkg = { name, args -> targetPkg(name, args) },
                    pidOf = { pkg -> pidOf(pkg) },
                    saveToolResult = { call, ok, output, elapsed ->
                        saveToolResult(call, ok, output, elapsed)
                    },
                    emitEvent = emitEvent,
                    gates = gates,
                )
                // 2026-10-31 协作式停止：工具批次结束后再检查一次（批次可能刚跑完最后一步）。
                StopBoundary.throwIfRequested(conversationId)
                toolCallsTotal += result.toolCalls.size
                // 2026-11-08 P1：复杂逆向/开发任务先计划（代码强制，最多提醒 1 次；重建上下文会重新注入）。
                if (step <= 2 &&
                    gates.planFirstNudges < 1 &&
                    !consultOnly &&
                    AgentLevels.needsPlanFirst(agentSpec.effective, userText) &&
                    result.toolCalls.none { it.name == "plan" || it.name == "todo_write" }
                ) {
                    gates.planFirstNudges++
                    val planNote = "【客户端·计划提醒】如果任务确实是多步，用 plan 记 2–3 步（每步做什么 + 怎么验收），" +
                        "然后继续执行；不要只输出计划，也不要等用户确认。缺关键信息才问用户。"
                    gates.planFirstInstruction = planNote
                    messages.add(LlmMessage(Role.USER, planNote))
                    emit(AgentEvent.RunNotice("已要求先给 3 步计划（每步带验收标准）"))
                }
                emit(AgentEvent.StepFinished(step))
                // DSH TokenMeter 接线：工具结果回灌后上报一次投影——界面"上下文 %"在运行中
                // 就能随本轮新增内容变化，而不是等下一次真实请求（参考值，不做门禁）。
                emitContextPressure(emitEvent, contextPressure, contextWindow)
                // 自动档中途领域升级（本地 suspend 函数：避免 flow lambda 的 invokeSuspend 超过 64KB）
                maybeUpgradeAutoDomain(step, result.toolCalls, result.fullText)
               step++
                // 断点续跑：每一步都更新进度（进程被杀时这里会留下 running + 步数）。
                com.mobileagent.agent.RunJournalStore.update(
                    appContext,
                    conversationId,
                    runTag,
                    step,
                    lastText,
                    toolCalls = toolCallsTotal,
                    promptTokens = flowUsages.sum().toLong(),
                    completionTokens = outputTokensTotal.toLong(),
                )
                // 失败自动重规划（2026-10-27 用户要求）：连续工具失败两次 → 不再让模型蛮干，
                // 要求它用 plan 更新失败步骤并调整后续路径；只提醒一次，避免无限循环。
                if (!replanNudged && consecutiveToolFailures >= 2) {
                    replanNudged = true
                    messages.add(
                        LlmMessage(
                            Role.USER,
                            // 2026-10-28：话术正文搬云端（agent.replan），占位符换成运行时事实。
                            CloudText.text(
                                "agent.replan",
                                "【自动重规划】连续 <count> 次工具失败：不要重复同一动作，" +
                                    "用 plan 调整后继续。",
                                "count" to consecutiveToolFailures,
                            ),
                        ),
                    )
                    emit(AgentEvent.RunNotice("连续工具失败，已要求模型自动重规划"))
                }
                // 自动档降档（本地 suspend 函数：调研阶段结束就收窄预算）
               // 用户要求"让 AI 自己判断要不要并行"：给模型一次明确的并行检查机会，
                // 而不是靠关键词提前决定。只提醒一次，避免唠叨。
                spawnCallsTotal += result.toolCalls.count { it.name.startsWith("spawn_") }
                // 专家档质量闸门：记录是否派过独立验收子代理（每轮只提醒一次）。
                verifierCallsTotal += result.toolCalls.count { call ->
                    call.name == "spawn_agents" && call.arguments.contains("verify")
                }
                if (!subagentNudged && spawnCallsTotal == 0 &&
                    // 2026-11-01：只有子代理真的在 tools 里才提醒"该派了"（自动档中途升专家不开放），
                    // 否则等于让模型去调一个不存在的工具。单一口径见 AgentLevels.subagentToolsExposed。
                    AgentLevels.subagentToolsExposed(agentSpec.effective) &&
                    // 2026-11-10：原来 step>=2 就提醒，普通单文件/单命令任务也被推去派团队，
                    // 报告回灌导致长文+绕圈。放宽到第 6 步，先让主模型自己走完常规路径。
                    step >= 6
                ) {
                    subagentNudged = true
                    messages.add(
                        LlmMessage(
                            Role.USER,
                            // 2026-10-28：话术正文搬云端（agent.parallel_check），占位符换成运行时事实。
                            CloudText.text(
                                "agent.parallel_check",
                                "【并行检查】已第 <step> 步仍没派子代理：有可并行部分就现在派，否则说明理由。",
                                "step" to step,
                            ),
                        ),
                    )
                    emit(AgentEvent.RunNotice("已提醒模型评估是否派并行子代理"))
                }
                // 收口软提醒（不中断）：档位越高越晚收口；只在恰好到阈值那一步发一次。
                // 弱模型没有这层外力会无上限小步空转（真机实测 15 轮才收一个简单分析）。
                if (!convergenceNudged && AgentLevels.shouldConverge(step, agentSpec)) {
                    convergenceNudged = true
                    messages.add(LlmMessage(Role.USER, AgentLevels.convergenceMessage(step)))
                    emit(AgentEvent.RunNotice("执行深度提醒：已到第 $step 步，开始收口交付。"))
                }
                if (step % agentSpec.safetyNoticeStep == 0) {
                    emit(AgentEvent.LongRunWarning(step))
                }
            }
            // 2026-10-31 协作式停止：正常收尾前最后检查一次（用户刚好在这时点停止 → 按取消收尾，
            // 不会再出现"已经停止却弹完成通知"）。
            StopBoundary.throwIfRequested(conversationId)
            // 收尾（回 KAI 前台 / 未验收提示 / 自动档轨迹 / running 日志 / RunCompleted）：
            // 2026-10-31 从 flow lambda 整体搬进 finalizeRun（只搬代码，行为不变）。
            finalizeRun(
                conversationId = conversationId,
                userText = userText,
                lastText = lastText,
                finalStepText = finalNoToolText,
                stepsRun = stepsRun,
                agentSpec = agentSpec,
                requestedLevel = requestedLevel,
                levelTrail = levelTrail,
                evidence = evidence,
                todoItems = gates.todoItems,
                uiTask = uiTask,
                canSeeScreen = canSeeScreen,
                runTag = runTag,
                emitEvent = emitEvent,
                gates = gates,
            )
        } catch (ce: CancellationException) {
            com.mobileagent.agent.RunJournalStore.finish(appContext, conversationId, runTag, "cancelled")
            approvalGate.cancelAll(conversationId)
            questionGate.cancelAll(conversationId)
            throw ce
        } catch (t: Throwable) {
            com.mobileagent.agent.RunJournalStore.finish(appContext, conversationId, runTag, "failed")
            // Wave2-A：不再抛一句英文异常给用户看。结构化总结让用户知道
            // "做到哪、为什么停、下一步怎么办"，同时保留原始错误便于排查。
            val reason = t.message ?: t.javaClass.simpleName
            val msg = buildStructuredSummary(
                title = "本轮未完成",
                lastText = lastText,
                steps = stepsRun,
                problem = reason,
                nextStep = recoveryHint(reason),
            )
            conversations.addErrorMessage(conversationId, msg)
            emit(AgentEvent.RunFailed(msg))
        } finally {
            // 任务结束清空工作区与运行上下文，避免影响其他会话
            // Coroutine context elements restore the previous session automatically.
            toolRegistry.clearScreenshotHandler(conversationId)
            // 清掉本轮启用的扩展工具组（下一轮从核心集合重新开始）
            runCatching { com.mobileagent.tools.ToolScopeState.clear(conversationId) }
            runCatching { com.mobileagent.tools.AgentRunLevelHolder.clear(conversationId) }
            // 2026-11-02 计划/目标模式：本轮模式只对本次运行有效，结束后清掉门禁状态。
            runCatching { com.mobileagent.tools.RunModeHolder.clear(conversationId) }
            // 收尾：kill 掉本轮 run_shell 起的后台进程（frida/python 服务等孤儿会导致发烫）
            runCatching { com.mobileagent.execution.BackgroundCleanup.cleanupForRun(runTag) }
        }
    }.flowOn(Dispatchers.Default)
        // 2026-10-27 整改（P0-6）：整个 Agent 循环移出主线程。
        // 旧实现 flow 直接跑在 RunCoordinator 的 Dispatchers.Main.immediate 上——
        // 建提示词（拼 1.6 万字）、估 token（扫全文）、扫笔记目录、跑敏感词正则全在主线程。
        // flowOn(Default) 只把**上游**（本 builder 内部）切走，下游 collect 仍在原 context，
        // 所以 UI 更新不受影响。

    /**
     * 仅调试（debug_op sysprompt）：按与 [run] 相同的输入组装一次系统提示词，供导出核对。
     *
     * run() 里的组装是流内闭包（依赖运行中的 history、droppedCount），这份把同样的输入重新取一遍，
     * 得到的是「任务开始时刻」的完整提示词（droppedCount=0）。
     * 输入变了它跟着变（技能/记忆/快捷路径/工作区/模型视觉能力）——两处使用同一套构建参数。
     */
    suspend fun buildSystemPromptForDebug(conversationId: Long): String {
        val appSettings = settings.settings.first()
        val conversation = conversations.getConversation(conversationId)
        // 2026-11-07 用户拍板：除云同步外全部免费 —— 调试导出的档位与生产一致，不再有会员降级。
        val debugLevel = AgentLevels.resolveForConversation(conversation?.agentLevel, appSettings.agentLevel)
        val agentSpec = AgentLevels.resolve(debugLevel, "")
        val config = settings.currentConfig()
        val canSeeScreen = appSettings.screenVisionEnabled && runCatching {
            val declared = settings.modelCache(appSettings.providerId)
                ?.models?.firstOrNull { it.id == config?.model }?.inputModalities.orEmpty()
            com.mobileagent.llm.ModelCapabilities.supportsVision(config?.model.orEmpty(), declared)
        }.getOrDefault(false)
        val systemText = SystemPrompt.build(
            deviceInfo = deviceInfo(),
            skills = runCatching { skills.listEnabledFresh() }.getOrDefault(emptyList()),
            invokedSkills = emptyList(),
            customInstructions = appSettings.customInstructions,
            workspacePath = conversation?.workspacePath,
            homePath = com.mobileagent.data.repo.KaiHome.sessionPath(appContext, conversationId),
            workspaceInstructions = SystemPrompt.loadWorkspaceInstructions(conversation?.workspacePath),
            mode = ChatMode.fromId(conversation?.mode),
            agentLevelFact = agentSpec.factLine,
            agentLevel = agentSpec.effective,
            // 与生产同一口径（单一口径见 AgentLevels.subagentToolsExposed）：调试导出不能
            // 出现"生产提示词说不能派子代理、导出却写可派"的不一致。
            subagentUsable = AgentLevels.subagentToolsExposed(agentSpec.effective),
            // 2026-11-07 全免费：能力目录不再乘会员态（参数保留但恒 true）。
            membershipActive = true,
            mcpCatalog = runCatching { toolRegistry.mcpCatalog() }.getOrDefault(emptyList()),
            experience = if (appSettings.memoryEnabled) {
                runCatching { experience.recall() }.getOrDefault(com.mobileagent.experience.Experience())
            } else {
                com.mobileagent.experience.Experience()
            },
            memoryEnabled = appSettings.memoryEnabled,
            canSeeScreen = canSeeScreen,
            userImagesPresent = runCatching {
                conversations.listMessages(conversationId)
                    .any { conversations.parseImages(it).isNotEmpty() }
            }.getOrDefault(false),
            shortcuts = runCatching { shortcutStore.list() }.getOrDefault(emptyList()),
            linuxEnvInstalled = com.mobileagent.execution.LinuxEnv.isReady(appContext),
            cloudBaseRules = contentSync.promptBaseRules(),
            cloudExtraRules = contentSync.promptExtraRules(),
            longTermMemory = if (appSettings.memoryEnabled) {
                runCatching { com.mobileagent.memory.LongTermMemory.injectable(appContext) }.getOrNull()
            } else {
                null
            },
            longTermMemoryPath = com.mobileagent.memory.LongTermMemory.pathForModel(appContext),
        )
        // 2026-11-07 P1.2：易变事实已移出 system，生产请求把它们放在**消息尾部快照**；
        // 调试导出把同一段快照附在后面，保证"导出的提示词"与真实请求一致（独立成块、不混进 system）。
        val snapshot = com.mobileagent.agent.prompt.RuntimeContextSnapshot.render(
            com.mobileagent.agent.prompt.RuntimeContextFacts(
                droppedCount = 0,
                currentTime = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date()),
            ),
        )
        return if (snapshot == null) {
            systemText
        } else {
            systemText + "\n\n【调试附注】以下为请求尾部的运行时上下文快照（不属于 system 正文）：\n" + snapshot
        }
    }

    private suspend fun deviceInfo(): String {
        // 屏幕尺寸：无障碍连着用它报的；没连就用系统显示 API 兜底（不依赖无障碍/root，
        // 任何机型都读得到）——以前没连无障碍时这里显示「未知」，白丢一条有用信息。
        val size = AgentAccessibilityService.instance?.screenSizePx() ?: realScreenSize()
        val screen = size?.let { "${it.first}x${it.second}px" } ?: "未知"
        // 屏幕通道：无障碍优先，没开但有 root 时走 root —— 所以这里不再写「请提醒用户开启无障碍」，
        // 只有两条通道都不可用时才由工具层在真正需要的那一刻提示一次。
        val channel = runCatching { deviceUi.describe() }.getOrDefault("未知")
        // 当前时间已移到提示词最末尾（SystemPrompt.currentTime）：放这里会让每轮前缀都变，
        // 供应商 prompt cache 永远命中不了（协议审计 P2-9）。
        // 带上厂商：ROM 差异（后台策略/权限行为）与厂商强相关，模型据此能更准地判断"本机特性"
        val maker = listOf(Build.MANUFACTURER, Build.MODEL).filter { it.isNotBlank() }.distinct().joinToString(" ")
        return "设备：Android ${Build.VERSION.RELEASE}（$maker），屏幕 $screen；屏幕通道：$channel"
    }

    /** 用系统显示 API 读真实分辨率（DisplayManager，不需要任何权限/root/无障碍）。 */
    private fun realScreenSize(): Pair<Int, Int>? = runCatching {
        val dm = appContext.getSystemService(android.hardware.display.DisplayManager::class.java)
        val display = dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY) ?: return@runCatching null
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
            metrics.widthPixels to metrics.heightPixels
        } else {
            null
        }
    }.getOrNull()

    companion object {
        /** 用户不可见的安全阀：跑满这么多步只提示一次，不中断任务。 */
        const val SAFETY_NOTICE_STEP = 300

        /**
         * 每条消息的固定开销（role/分隔符），与 TokenEstimator.estimateMessages 的 4 token/条同口径。
         * P1.2：估算"请求尾部运行时上下文快照"时补上，保持估算与实发请求一致。
         */
        private const val ESTIMATE_PER_MESSAGE_OVERHEAD = 4

        /**
         * 成本提示阈值：累计输入 token 每到一个 350K 就提示一次（只提示，不中断）。
         *
         * 2026-10-29 由 2M 下调：快速档每步固定开销约 16.6K tokens，2M 要跑 120 步才触发，
         * 真机上几乎等于"永不提示"——而用户恰恰是在 30-100 步这种量级上被账单咬到的。
         * 350K ≈ 20 步左右触发第一次，用户还有充分时间决定停/换档。
         * 这只是**软提示**，不设步数上限、不中断任务（用户明确要求过）。
         */
        const val COST_NOTICE_TOKENS = 350_000

        /** 空答复补交上限：模型只思考不回答时最多催 2 次，防止无限循环（2026-11-06）。 */
        const val MAX_EMPTY_ANSWER_NUDGES = 2

        /** 没有最终答复时给用户的标注（finalizeRun 落 NOTICE + 拼进最终文本）。 */
        const val EMPTY_FINAL_NOTICE =
            "（本轮没有生成最终答复，已如实标注；可展开上方步骤查看执行过程，或点「继续」让它汇报结果。）"

        /** 纯逻辑：本步是否该要求模型补交可见答复（无正文 + 还没催满）。 */
        fun shouldNudgeEmptyAnswer(assistantText: String, nudges: Int): Boolean =
            assistantText.isBlank() && nudges < MAX_EMPTY_ANSWER_NUDGES

        /**
         * 纯逻辑：最终答复取值（2026-11-06 A/B 修复）。
         * - 最后一步有正文 → 用它（正常路径）；
         * - 最后一步只有思考（空）→ **不把更早的进度句冒充最终答复**：保留过程摘要但加明确标注；
         *   连过程摘要都没有就只显示标注。
         */
        fun composeFinalAnswer(finalStepText: String?, lastText: String?): String {
            val step = finalStepText?.trim().orEmpty()
            if (step.isNotEmpty()) return step
            val last = lastText?.trim().orEmpty()
            return if (last.isEmpty()) EMPTY_FINAL_NOTICE else last + "\n\n" + EMPTY_FINAL_NOTICE
        }

        /** 单条工具结果回灌给模型的上限（字符）：超过就把全文写会话目录，只给路径+首尾摘要。 */
        const val TOOL_OUTPUT_MAX_CHARS = 12_000

        /** 单步所有工具结果的聚合预算（字符）：超出部分一律落文件，防止一步吃掉窗口。 */
        const val STEP_TOOL_OUTPUT_BUDGET_CHARS = 24_000

        /** 单步预算用尽后，每条结果至少保留的字符数（否则一步里后续小结果全被挤掉）。 */
        const val MIN_TOOL_OUTPUT_SLICE_CHARS = 1_500

        /** 落盘保留的全文上限（字符）：防止异常巨大的工具结果把用户存储写爆。 */
        const val SPILL_MAX_CHARS = 2_000_000

        /** 每个会话最多保留的工具输出全文文件数（复审 P1-3；超出按修改时间删最旧）。 */
        const val MAX_TOOL_OUTPUT_FILES = 40

        /** 工具输出全文保留时长：7 天（复审 P1-3）。 */
        const val TOOL_OUTPUT_RETENTION_MS = 7L * 24 * 60 * 60 * 1000

        /**
         * 计算应删除的工具输出文件（纯函数，复审 P1-3）：超过保留期、或超出每会话数量上限的最旧文件。
         * @param files (absolutePath, lastModifiedMillis) 列表
         */
        internal fun toolOutputsToDelete(
            files: List<Pair<String, Long>>,
            now: Long,
            maxFiles: Int = MAX_TOOL_OUTPUT_FILES,
            retentionMs: Long = TOOL_OUTPUT_RETENTION_MS,
        ): List<String> {
            val sorted = files.sortedByDescending { it.second }
            return sorted.mapIndexedNotNull { index, (path, modified) ->
                when {
                    now - modified > retentionMs -> path
                    index >= maxFiles -> path
                    else -> null
                }
            }
        }

        /** 执行保留策略删除（IO；失败忽略——清理不能影响任务）。 */
        internal fun pruneToolOutputs(dir: java.io.File) {
            val now = System.currentTimeMillis()
            val files = dir.listFiles { f -> f.isFile }
                ?.map { it.absolutePath to it.lastModified() }
                ?: return
            toolOutputsToDelete(files, now).forEach { path ->
                runCatching { java.io.File(path).delete() }
            }
        }

        /**
         * 会写文件的工具：它们的检查点清单可以用来确认"改动真的发生了"（EvidenceGate）。
         *
         * `apply_draft` 必须在这里：它是把子代理草稿一步落到目标路径的**写盘工具**，
         * 漏了它就会出现"草稿落盘了、证据闸门却以为没改动"（不需要验收就能收尾）。
         */
        val FILE_MUTATING_TOOLS: Set<String> =
            setOf("write_file", "edit_file", "apply_patch", "apply_draft")

        /** 只读调研类工具（自动档判断"多路独立调研"→ 中途升档用）。 */
        val RESEARCH_TOOL_NAMES: Set<String> = setOf(
            "web_search", "web_fetch", "read_file", "list_dir", "search_files", "http_request",
            // 2026-10-27 代码库智能：repo_map/search_code 属于只读调研，自动档按它们判断多路调研。
            "repo_map", "search_code",
        )

        /**
         * 累计一步的估算花费（美元，按内置价目表）。**预留工具函数，勿在 flow lambda 里内联调用**：
         * AgentLoop 的 invokeSuspend 已贴 JVM 64KB 方法上限，任何取价/格式化都要走这里，
         * 否则会 "Method too large"（2026-10-29 实测）。
         */
        internal fun addCostUsd(
            acc: Double,
            modelId: String,
            promptTokens: Int,
            completionTokens: Int,
            cachedTokens: Int,
        ): Double = acc + (
            com.mobileagent.llm.ModelPricing.costOf(modelId, promptTokens, completionTokens, cachedTokens)
                ?: 0.0
            )

        /** 成本提示文案（含 ¥ 估算）。同样：只能在 UI/日志侧调用，不要塞回 flow lambda。 */
        internal fun costNoticeText(totalPrompt: Int, costUsd: Double): String {
            val money = if (costUsd > 0) {
                "（约 ¥" + String.format(java.util.Locale.US, "%.2f", costUsd * 7.1) +
                    "，缓存命中会显著更低）"
            } else {
                ""
            }
            return "本轮已累计 " + (totalPrompt / 1000) + "K 输入 tokens" + money +
                "；任务继续，可随时停止或换快速档。"
        }

        /** 工具参数是否为合法 JSON 对象（不合法/被截断的绝不能当空参数执行）。 */
        fun isValidToolArguments(raw: String): Boolean = try {
            todosJson.parseToJsonElement(raw.ifBlank { "{}" }) is kotlinx.serialization.json.JsonObject
        } catch (t: Throwable) {
            false
        }

        /** finish_reason 是否代表"输出被长度上限截断"（各协议大小写/命名不同）。 */
        fun isTruncatedFinishReason(reason: String?): Boolean {
            val r = reason?.trim()?.lowercase() ?: return false
            return r == "length" || r.contains("max_tokens") || r.contains("max_output_tokens") ||
                r.contains("max_completion_tokens")
        }

        /** 本步剩余预算下，一条工具结果最多给模型多少字符；返回 0 = 预算已用尽（走落盘）。 */
        fun toolOutputSlice(stepUsed: Int, stepBudget: Int = STEP_TOOL_OUTPUT_BUDGET_CHARS): Int {
            val remaining = (stepBudget - stepUsed).coerceAtLeast(0)
            return if (remaining <= 0) 0 else minOf(TOOL_OUTPUT_MAX_CHARS, remaining)
        }

        /**
         * 失败/未验收收尾的结构化总结（中文、纯函数、可单测）。
         *
         * 为什么：用户看到的应该是"做到哪、为什么停、下一步"，而不是
         * `执行出错：HTTP 400: ...` 这种只有开发者看得懂的句子。
         */
        fun buildStructuredSummary(
            title: String,
            lastText: String?,
            steps: Int,
            problem: String,
            nextStep: String,
        ): String = buildString {
            // 复审（Lead 点名）：卡点/下一步/阶段性结论都会进 DB、聊天、导出、云同步，
            // 原始异常里可能带 `sk-...` 之类的 Key —— 一律先过 SensitiveRedactor。
            // 脱敏规则是正则匹配、与是否含中文无关，所以中文错误文案也会照常脱敏。
            val safeProblem = com.mobileagent.util.SensitiveRedactor.redact(problem).orEmpty()
            val safeNext = com.mobileagent.util.SensitiveRedactor.redact(nextStep).orEmpty()
            append("## ").append(title.ifBlank { "本轮未完成" }).append('\n')
            append("- 进度：已执行 ").append(steps.coerceAtLeast(0)).append(" 步\n")
            val done = lastText?.trim()?.takeIf { it.isNotEmpty() }
            append("- 已完成：").append(
                done?.let {
                    val safeDone = com.mobileagent.util.SensitiveRedactor.redact(
                        it.replace(Regex("\\s+"), " ").take(120),
                    ).orEmpty()
                    "已产出阶段性结论（" + safeDone + "）"
                } ?: "暂无可用的阶段性结论（工具结果都已保存在任务记录里）",
            ).append('\n')
            append("- 卡点：").append(safeProblem.trim().ifEmpty { "未知原因" }).append('\n')
            append("- 下一步：").append(safeNext.trim().ifEmpty { "可以直接说「继续」，或补充信息后重试。" })
        }

        /**
         * 「模型这一步没回数据」的收尾总结。
         *
         * 为什么抽成函数：AgentLoop 的 flow lambda 已贴 JVM 64KB 方法上限
         * （2026-10-29 亲测加几行就 `Method too large`），这类多参数字面量调用
         * 留在 lambda 里纯粹占字节码。新收尾文案请一并抽到这里。
         */
        internal fun noModelDataSummary(lastText: String?, step: Int): String = buildStructuredSummary(
            title = "本轮未完成",
            lastText = lastText,
            steps = step,
            problem = "这一步模型始终没有回数据（已自动重连过）。",
            nextStep = "已完成的步骤和工具结果都存下来了，直接说「继续」就能接着往下做。",
        )

        /** 「模型返回空流」的收尾总结（同上，抽出来省 lambda 字节码）。 */
        internal fun emptyStreamSummary(lastText: String?, step: Int): String = buildStructuredSummary(
            title = "本轮未完成",
            lastText = lastText,
            steps = step,
            problem = "模型返回了空流（没有文本、思考或工具调用）。",
            nextStep = "检查网络/供应商后点「继续」；如果反复出现，换一个渠道或模型试试。",
        )

        /** 根据错误文案给"下一步怎么办"的中文可操作建议（纯函数，可单测）。 */
        internal fun recoveryHint(reason: String): String {
            val r = reason.lowercase()
            return when {
                isContextOverflow(com.mobileagent.llm.LlmException(reason)) ->
                    "点「继续」会自动压缩历史后重试；如果反复出现，换上下文更大的模型。"

                r.contains("http 401") || r.contains("unauthorized") || r.contains("invalid api key") ||
                    r.contains("401") ->
                    "到「我的 → 模型与渠道」检查 API Key 是否有效/过期。"

                r.contains("http 402") || r.contains("余额") || r.contains("quota") || r.contains("insufficient") ->
                    "检查账号余额/额度，或换一个渠道。"

                r.contains("http 429") || r.contains("rate limit") ->
                    "被限流了：等 1 分钟再点「继续」，或在设置里换渠道。"

                r.contains("tool_calls") &&
                    (r.contains("tool messages") || r.contains("tool_message") ||
                        r.contains("tool_call_id") || r.contains("tool response")) ->
                    "对话历史里的工具调用配对异常（已尝试自动重建历史）；点「继续」一般能接上，" +
                        "若反复出现请把这条错误发我排查。"

                r.contains("http 400") ->
                    "请求被上游拒绝（参数/上下文问题）：点「继续」会自动压缩重试；仍失败请把这条错误发我排查。"

                r.contains("timeout") || r.contains("超时") || r.contains("no content") ||
                    r.contains("流") || r.contains("中断") ->
                    "网络/上游不稳定：检查网络后点「继续」；已执行的工具结果都保留着。"

                else -> "已完成的步骤和工具结果都存下来了：点「继续」接着做，或把这段错误发我排查。"
            }
        }

        /**
         * 判断一个错误是不是"上下文超出窗口"。
         *
         * 各家的措辞不一样（而且会被包成 LlmException("HTTP 400: …")），所以按关键字认。
         * 宁可漏判（那就照常失败，用户至少看到真实原因），也不要误判成超限后白白压缩一遍。
         */
        fun isContextOverflow(t: Throwable): Boolean {
            val message = (t.message ?: "").lowercase()
            if (message.isEmpty()) return false
            // 明确的上下文/长度超限措辞（各家写法）。
            val explicit = listOf(
                "context_length_exceeded",
                "context length",
                "maximum context",
                "context window",
                "too many tokens",
                "reduce the length",
                "prompt is too long",
                "input is too long",
                "上下文长度",
                "上下文超出",
            ).any { message.contains(it) }
            if (explicit) return true
            // 泛化短语（"exceeds the maximum"/"too large"）必须同时提到 context；
            // 否则 max_tokens 过大/图片过大/参数非法等 400 会被误判成超限，
            // 在低占用时白白压缩一遍（2026-11-09 真机：才用 8% 就触发压缩）。
            val generic = listOf("exceeds the maximum", "too large").any { message.contains(it) }
            return generic && message.contains("context")
        }

        /**
         * 判断一个错误是不是"工具调用配对损坏"（OpenAI 协议：assistant 的 tool_calls 必须
         * 紧跟每个 call 的 tool 响应）。2026-10-31 真机长任务末尾出现过一次：上游 400，
         * 且后续每一步都会 400。认出后重建历史重试一次，不让整轮任务直接死掉。
         */
        fun isToolPairingError(t: Throwable): Boolean {
            val message = (t.message ?: "").lowercase()
            if (message.isEmpty()) return false
            val mentionsCalls = message.contains("tool_calls") || message.contains("tool calls")
            val mentionsResponses = message.contains("tool messages") ||
                message.contains("tool_message") ||
                message.contains("tool_call_id") ||
                message.contains("tool response")
            return mentionsCalls && mentionsResponses
        }

        private val todosJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

        /** 解析 todo_write 的参数，得到任务清单（供 UI 与历史恢复复用）。 */
        fun parseTodos(argumentsJson: String): List<TodoItem>? = try {
            val root = todosJson.parseToJsonElement(argumentsJson)
                as? kotlinx.serialization.json.JsonObject ?: return null
            val array = root["todos"] as? kotlinx.serialization.json.JsonArray ?: return null
            val items = array.mapNotNull { element ->
                val obj = element as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
                val text = (obj["text"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val status = normalizeTodoStatus(
                    (obj["status"] as? kotlinx.serialization.json.JsonPrimitive)?.content,
                )
                TodoItem(text, status)
            }
            items.ifEmpty { null }
        } catch (t: Throwable) {
            null
        }
    }
}

