package com.mobileagent.ui.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import android.util.Base64
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.agent.AgentLevel
import com.mobileagent.agent.AgentLevelRuntime
import com.mobileagent.agent.AgentLevels
import com.mobileagent.agent.AgentLoop
import com.mobileagent.agent.ChatMode
import com.mobileagent.agent.ContextCompactor
import com.mobileagent.agent.ContextBudget
import com.mobileagent.agent.PromptContextBuilder
import com.mobileagent.agent.ConversationRunState
import com.mobileagent.agent.LiveRunState
import com.mobileagent.agent.QueuedMessage
import com.mobileagent.agent.RunCoordinator
import com.mobileagent.agent.RunJournal
import com.mobileagent.agent.RunJournalStore
import com.mobileagent.agent.RunRegistry
import com.mobileagent.agent.TodoItem
import com.mobileagent.agent.ToolCard
import com.mobileagent.agent.ToolStatus
import com.mobileagent.agent.ViewingState
import com.mobileagent.agent.artifacts.TurnArtifacts
import com.mobileagent.agent.artifacts.TurnArtifactsRepository
import com.mobileagent.data.db.ConversationEntity
import com.mobileagent.data.db.MessageRole
import com.mobileagent.data.db.MessageRow
import com.mobileagent.data.db.SkillEntity
import com.mobileagent.data.profile.ExifOrientation
import com.mobileagent.data.repo.ConversationRepository
import com.mobileagent.data.repo.FileAttachment
import com.mobileagent.data.repo.SkillRepository
import com.mobileagent.data.settings.AppSettings
import com.mobileagent.data.settings.ProviderSummary
import com.mobileagent.data.settings.SettingsRepository
import com.mobileagent.llm.ModelInfo
import com.mobileagent.llm.ReasoningEffort
import com.mobileagent.service.PermissionRequest
import com.mobileagent.service.PermissionRequestNotice
import com.mobileagent.service.AgentAccessibilityService
import com.mobileagent.tools.ApprovalMode
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 上下文用量（用于顶栏与详情弹窗展示）。 */
data class ContextUsageState(
    val lastPromptTokens: Int?,
    val estimatedTokens: Int,
    val contextWindow: Int,
    val messageCount: Int,
    val hasSummary: Boolean,
    /** 最近一次请求命中缓存的 token 数；端点未提供时为 null */
    val cachedTokens: Int? = null,
    /** 生成速度（completion tokens / 秒）：由相邻两次用量事件的时间差估算，算不出时为 null */
    val tokensPerSec: Float? = null,
    /** 本会话累计消耗（prompt + completion，按每次请求全量计），用于"总共花了多少" */
    val totalTokens: Long = 0L,
    /**
     * 真实压缩线（token，与 AgentLoop 同一公式见 [ContextBudget]）。
     * 0 = 未知。
     *
     * 2026-11-02 起压缩线 = **当前生效窗口 × 70%**（不再有 9.2 万硬顶）；
     * 底部百分比仍按“占模型窗口”显示，所以到 70% 就是压缩点。
     */
    val compactLimitTokens: Int = 0,
    /**
     * 预计**下一次**请求的 prompt 体积（TokenMeter 投影，参考值；运行中由运行层实时上报）。
     *
     * 与 [lastPromptTokens]（真值锚点）和 [estimatedTokens]（按历史全量估算）都不是同一事实：
     * 它是"上次实测 + 之后本轮新增内容的启发式增量"，任务跑着时会先于下一次真实请求变化，
     * 让用户提前看到上下文在涨。**不参与计费，也不作为压缩判断依据**（压缩判断见 ContextBudget）。
     * null = 本轮还没有真实 usage 锚点（或刚压缩完，等下一次请求重新锚定）。
     */
    val projectedTokens: Int? = null,
) {
    /**
     * 当前上下文占用（token）：上次实测、本地估算、运行中投影三者取最大（唯一口径见 [ContextBudget.usedTokens]）。
     *
     * 不能只看上次实测：压缩把它作废后（历史换成摘要+尾窗）继续用旧值，圆环会永远停在 100%；
     * 也不能只看估算：估算低于真实 tokenizer 结果时，会出现"圆环 80% 却不压缩"；
     * 运行中投影（[projectedTokens]）覆盖"上次请求之后本轮新增的内容"，让圆环在任务跑着时也动。
     */
    val used: Int get() = maxOf(ContextBudget.usedTokens(lastPromptTokens, estimatedTokens), projectedTokens ?: 0)

    /** 占**模型窗口**的比例；压缩线=窗口×70%，所以到 70% 即自动压缩点。 */
    val ratio: Float
        get() = if (contextWindow <= 0) 0f else (used.toFloat() / contextWindow).coerceIn(0f, 1f)

    /** 压缩线占窗口的比例（默认 0.70）；窗口/压缩线未知时为 0。 */
    val compactPercent: Float
        get() = if (contextWindow <= 0 || compactLimitTokens <= 0) 0f
        else (compactLimitTokens.toFloat() / contextWindow).coerceIn(0f, 1f)

    /** 上下文缓存命中率（0..1）；无缓存数据时为 null。 */
    val cacheHitRatio: Float?
        get() = if (cachedTokens != null && lastPromptTokens != null && lastPromptTokens > 0) {
            (cachedTokens.toFloat() / lastPromptTokens).coerceIn(0f, 1f)
        } else {
            null
        }
}

sealed interface DisplayItem {
    val key: String

    data class UserMsg(
        override val key: String,
        val messageId: Long,
        val text: String,
        val images: List<String> = emptyList(),
        val files: List<FileAttachment> = emptyList(),
        /** 消息创建时间：新发的消息用它判断"要不要播放入场动画"，历史消息不播 */
        val createdAt: Long = 0,
    ) : DisplayItem

    data class AssistantMsg(
        override val key: String,
        val messageId: Long = 0,
        val text: String,
        val tools: List<ToolCard>,
        val live: Boolean = false,
        /**
         * 思考链正文：live 步骤直接来自 `step.thinking`；
         * 历史消息默认 null（不随消息列表整行加载），首次展开时由 [ChatViewModel.loadThinking] 懒加载。
         */
        val thinking: String? = null,
        /**
         * 思考链字符数（DB 里 `length(thinking)`）。
         * 历史消息未加载正文时用它显示「已深度思考（N 字）」，避免把整段思考塞进 UI 状态。
         */
        val thinkingLength: Int = 0,
        /** 这条回答的用量信息（输入/输出 token · 缓存 · 花费 · 耗时）；老消息无数据时为 null */
        val stats: String? = null,
        /**
         * 回复里提到的**产物文件**解析出的真实路径（给回复下方的「打开」卡片）。
         * 只在任务结束后对最后一条回复计算；对不上真实路径就为空（绝不瞎猜）。
         */
        val deliverables: List<String> = emptyList(),
        /**
         * 工具截图/证据图的本机路径（`attachmentsJson` 里的路径元素，**不是** base64）。
         *
         * 为什么需要：截图落库时是"assistant + 空正文 + 附件路径"（ConversationRepository.addImageMessage），
         * 以前聊天页没有字段能展示它，用户只能去工具卡里点文件链接——"我截图确认了"在对话里看不见。
         * UI 由 audit-ui 消费（缩略图/全屏查看）。
         */
        val evidenceImages: List<String> = emptyList(),
    ) : DisplayItem

    data class ErrorMsg(
        override val key: String,
        val text: String,
        /** 这条错误前面有一条"已保留的半截回答"：可以一键从断点继续，而不是从头重写 */
        val canContinue: Boolean = false,
        /** 原始错误（未本地化）：「复制」按钮给诊断/报修用，展示仍用本地化 text。 */
        val raw: String = "",
    ) : DisplayItem

    data class NoticeMsg(override val key: String, val text: String) : DisplayItem
}

/** 中断后能否「继续生成」：前面必须有一条已保留的半截回答（正文或思考都算）。 */
internal fun canContinueFrom(previous: DisplayItem?): Boolean =
    previous is DisplayItem.AssistantMsg &&
        (previous.text.isNotBlank() || previous.thinkingLength > 0 || !previous.thinking.isNullOrBlank())

data class SkillSuggestion(val name: String, val description: String)

/**
 * 「编辑重发」回填给输入框的草稿（Wave2-B 契约）：
 * 文本 + 原消息的图片/文件附件。**UI 负责把内容 append 到用户已输入的草稿**，
 * 不要直接覆盖（用户可能正在写下一句）。
 */
data class DraftMessage(
    val text: String,
    val images: List<String> = emptyList(),
    val files: List<FileAttachment> = emptyList(),
) {
    val isEmpty: Boolean
        get() = text.isBlank() && images.isEmpty() && files.isEmpty()
}

data class ChatUiState(
    val items: List<DisplayItem> = emptyList(),
    /** 当前会话 id：界面用它做 per-会话的滚动锚点（Bug 2 修复）。 */
    val conversationId: Long? = null,
    val running: Boolean = false,
    val canSend: Boolean = false,
    /** 是否已配置好模型：空会话欢迎页据此给出「去配置」引导。 */
    val configured: Boolean = true,
    /** 用户尝试发送时发现没配置 AI 服务：弹窗明确告诉他"必须配置"（不是一闪而过的提示）。 */
    val configRequired: Boolean = false,
    val notice: String? = null,
    /** 运行时缺权限的弹窗请求（屏幕控制/文件访问）；null = 不显示。 */
    val permissionRequest: PermissionRequest? = null,
    val title: String = "新对话",
    /** 当前会话元数据是否已加载完（否则 UI 不该把它画成"新对话/空会话"）。 */
    val conversationLoaded: Boolean = false,
    /** 当前会话的消息是否已加载完（区分"真空会话"和"还没加载"）。 */
    val messagesLoaded: Boolean = true,
    val workspace: String? = null,
    val mode: ChatMode = ChatMode.DEFAULT,
    val approvalMode: ApprovalMode = ApprovalMode.AUTO,
    val modelId: String = "",
    val modelDisplay: String = "",
    val effort: ReasoningEffort = ReasoningEffort.DEFAULT,
    /** 当前模型支持的强度档位（来自官方声明或模型族推断） */
    val efforts: List<ReasoningEffort> = listOf(ReasoningEffort.DEFAULT),
    /** 档位来源，用于在界面上说明依据 */
    val effortSource: com.mobileagent.llm.ModelCapabilities.EffortSource =
        com.mobileagent.llm.ModelCapabilities.EffortSource.ASSUMED,
    /** 执行模式：日常/开发/逆向/自动。和模型推理强度是两回事。 */
    val agentLevel: AgentLevel = AgentLevel.AUTO,
    val availableModels: List<ModelInfo> = emptyList(),
    /**
     * 已配置的供应商（各自带模型列表）：输入框的模型面板按供应商分组展示，
     * 选中别家的模型 = 一次把供应商 + 模型都切过去（用户要求：不要每次都回设置重填）。
     */
    val providers: List<ProviderSummary> = emptyList(),
    val context: ContextUsageState? = null,
    val skills: List<SkillSuggestion> = emptyList(),
    val compacting: Boolean = false,
    /**
     * 已发出停止请求、正在等当前步骤返回（Wave2-B 契约，UI 用它把停止键换成"正在停止…"）。
     * 数据源：RunCoordinator 的会话状态 `ConversationRunState.cancelling`（mirrorRunState 镜像）。
     */
    val cancelling: Boolean = false,
    /**
     * 最近一次成功导出的 Markdown 文件绝对路径（Wave2-B 契约）：
     * UI 拿它弹系统分享（FileProvider）；消费完调用 clearExportedFile() 清空，避免重复弹。
     */
    val exportedFile: String? = null,
) {
    /** 强度入口：官方声明支持、或按模型族推断支持时都展示（未知模型默认展示通用档位） */
    val hasEffortOptions: Boolean
        get() = effortSource != com.mobileagent.llm.ModelCapabilities.EffortSource.UNSUPPORTED &&
            efforts.size > 1
}
@HiltViewModel
class ChatViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val conversations: ConversationRepository,
    private val settings: SettingsRepository,
    /** 云端完整提示词是否就绪：没就绪时不放任务（2026-11-15 审计 P0-2.3）。 */
    private val contentSync: com.mobileagent.data.repo.ContentSyncRepository,
    private val agentLoop: AgentLoop,
    private val skills: SkillRepository,
    private val compactor: ContextCompactor,
    private val approvalGate: com.mobileagent.tools.ApprovalGate,
    private val questionGate: com.mobileagent.tools.QuestionGate,
    private val voiceController: com.mobileagent.voice.VoiceInputController,
    /** 回答朗读（系统 TTS，2026-11-11）：手动朗读 + 完成后自动朗读。 */
    private val ttsController: com.mobileagent.voice.TtsController,
    /** 应用级运行中枢：任务生命周期与界面解耦（多话题并行 / 切页不打断）。 */
    private val runCoordinator: RunCoordinator,
    /** 全局唯一的运行注册表（会话列表的转圈/蓝点读的是它，必须是同一个实例）。 */
    private val runRegistry: RunRegistry,
    /** 当前正在查看的会话（供运行层判断是否需要提醒）。 */
    private val viewing: ViewingState,
    /** 开箱向导 → 聊天输入框的一次性交接（完成页点了示例任务时用）。 */
    private val setupHandoff: com.mobileagent.agent.SetupHandoff,
    /** 系统分享/划词入口 → 聊天输入框的一次性交接。 */
    private val shareHandoff: com.mobileagent.agent.ShareHandoff,
    /** 复杂任务 3 步计划（辅助请求；失败不阻断）。 */
    private val taskPlanner: com.mobileagent.agent.TaskPlanner,
    /** 输入框「✨ 优化提示词」的一次性改写调用（2026-11-02）。 */
    private val promptOptimizer: com.mobileagent.agent.PromptOptimizer,
    /**
     * P0.3 轮末「交付/改动」卡片的**唯一读取路径**（内存优先、会话事件兜底）。
     * 界面只拿它给的 [turnArtifactsFlow]，不自己读事件文件/内存 store。
     */
    private val turnArtifacts: TurnArtifactsRepository,
) : ViewModel() {

    // 2026-11-19：删除会话状态行插件徽标（用户实机反馈违和：普通聊天也常驻"插件 xxx +6"，
    // 与上下文/缓存挤一行还换行错位）。插件的可见入口是工具栏盾牌图标 + 插件页；
    // PluginRepository 回归懒加载（进插件页才 ensureLoaded），不再在聊天 VM 里预热。

    /**
     * 已落库消息 + 它属于哪个会话。
     * 带上会话 id 才能在 combine 里做门控：切换瞬间不会把上一个会话的消息画在新会话上（Bug 2）。
     *
     * 用轻量投影 [MessageRow]（P0-8）：不加载 thinking 正文，长会话每步重建不再反复搬运大字符串。
     */
    private data class PersistedMessages(val conversationId: Long?, val messages: List<MessageRow>)

    private val persisted = MutableStateFlow(PersistedMessages(null, emptyList()))

    /**
     * 历史消息懒加载出来的思考链正文（messageId → thinking）。
     * 只有用户点开某条思考卡时才写入；live 流式思考不经过这里（直接来自 step.thinking）。
     */
    private val _loadedThinking = MutableStateFlow<Map<Long, String>>(emptyMap())

    /** 正在查库的思考 ids：防止用户反复点展开时重复查询（UI 侧用"未加载"表示转圈）。 */
    private val thinkingLoading = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    /** 当前会话 id（随切换更新；实时 UI 事件只作用于它）。 */
    /** 复杂任务先确认计划的提案（null = 没有待确认计划）。 */
    data class PlanProposal(
        val conversationId: Long,
        val originalText: String,
        val images: List<String>,
        val files: List<FileAttachment>,
        val steps: List<String> = emptyList(),
        val loading: Boolean = false,
    )

    private val _pendingPlan = MutableStateFlow<PlanProposal?>(null)
    val pendingPlan: StateFlow<PlanProposal?> = _pendingPlan

    private val _activeId = MutableStateFlow<Long?>(null)
    private var activeId: Long? = null

    /**
     * 上一轮任务的「交付/改动」卡片数据（P0.3）；null = 不显示。
     *
     * 生命周期约定（与运行态严格同步）：
     * - 任务开始 / 切换会话：立即清空（绝不把上一轮或上一个会话的卡片留在屏幕上）；
     * - 轮末（running true→false）：异步刷新一次，读到的就是刚结束这一轮的产物；
     * - App 重启后重新进入会话：由 [refreshTurnArtifacts] 从会话事件日志兜底恢复。
     *
     * 名字避开构造参数 [turnArtifacts]（同名属性在 Kotlin 里是重复声明）。
     */
    private val _turnArtifacts = MutableStateFlow<TurnArtifacts?>(null)

    /** 给界面的只读流；UI 只消费这一条，不另开读取路径。 */
    val turnArtifactsFlow: StateFlow<TurnArtifacts?> = _turnArtifacts

    /** 当前展示会话的实时视图（RunCoordinator 的镜像，供 combine 使用）。 */
    private val run = MutableStateFlow<LiveRunState?>(null)

    /** 运行状态是否在跑：用于在起跑/收尾时刷新用量与条数。 */
    private var mirroredRunning = false

    /**
     * 上一次镜像到的「压缩中」状态：压缩结束时立刻刷新用量。
     * 压缩会把上下文从 100% 压到很小，但界面缓存的上次请求用量还是旧值；
     * 不主动刷新就会一直显示压缩前的百分比（用户反馈的第二个 bug）。
     */
    private var mirroredCompacting = false

    private val _runStartAt = MutableStateFlow(0L)
    val runStartAt: StateFlow<Long> = _runStartAt

    /**
     * 上一次被进程杀掉/中断的任务日志（断点续跑）：只显示在**当前会话**、且当前没有任务在跑。
     * 用户点「继续」会带上下文从断点开始；点忽略/发新消息会清掉日志。
     */
    private val _pendingResume = MutableStateFlow<RunJournal?>(null)
    val pendingResume: StateFlow<RunJournal?> = _pendingResume

    /**
     * 本轮执行模式的实际解析结果（自动档显示"自动→开发"等）。
     * 数据源：RunCoordinator 的 ConversationRunState.agentLevel（mirrorRunState 镜像）。
     * 用户反馈（2026-10-27）：自动档会智能切换，但界面上看不到当前到底是哪档。
     */
    private val _agentLevelRuntime = MutableStateFlow<AgentLevelRuntime?>(null)
    val agentLevelRuntime: StateFlow<AgentLevelRuntime?> = _agentLevelRuntime

    private val notice = MutableStateFlow<String?>(null)
    private val _configRequired = MutableStateFlow(false)

    /** 「停止已发出、等待当前步骤返回」的镜像（数据源：ConversationRunState.cancelling）。 */
    private val _cancelling = MutableStateFlow(false)

    /** 上一轮是否被用户主动停止（数据源：ConversationRunState.lastRunStopped；用于「已停止」标题）。 */
    private val _lastRunStopped = MutableStateFlow(false)
    val lastRunStopped: StateFlow<Boolean> = _lastRunStopped

    /** 最近一次导出成功的文件路径（UI 消费后调 clearExportedFile 清空）。 */
    private val _exportedFile = MutableStateFlow<String?>(null)

    /**
     * 「编辑重发」确认框要显示的真实删除条数（DB COUNT(id > 该消息)）。
     * UI 打开对话框前调用 [requestEditResendCount] 查询；null = 查询中/未请求。
     */
    private val _editResendFollowingCount = MutableStateFlow<Int?>(null)
    val editResendFollowingCount: StateFlow<Int?> = _editResendFollowingCount

    /** 会先 stopAndJoin/改消息的互斥动作（重试/继续/编辑重发）：同一会话同时只允许一个。 */
    private val actions = ConversationActionGate()

    /** 连点发送去重（同一会话同一内容 1 秒内只接受一次，防双击双发）。 */
    private val duplicateSend = DuplicateSendGuard(windowMs = 1_000L)

    /**
     * 本轮任务级回滚清单（对标 Cline/Claude 的 checkpoint rewind）：
     * 有内容时聊天页显示「本轮改动了 N 个文件 · 可回滚」条，
     * 支持只回滚文件 / 只回滚对话 / 两者都回滚。只保留最近一轮。
     */
    private val _rollbackInfo = MutableStateFlow<com.mobileagent.checkpoint.RunCheckpointStore.Summary?>(null)
    val rollbackInfo: StateFlow<com.mobileagent.checkpoint.RunCheckpointStore.Summary?> = _rollbackInfo

    /** 运行时缺权限的弹窗：只在工具真实失败时点亮（同类每轮去重）。 */
    private val permissionRequest = MutableStateFlow<PermissionRequest?>(null)
    // 占位值用 hasApiKey=true → configured 计算为 true，避免"设置还没加载完"的几帧里
    // 空会话页闪出「还没有配置 AI 服务」（2026-10-30 用户反馈的假象；真实设置一到就被覆盖）。
    private val appSettings = MutableStateFlow(AppSettings(hasApiKey = true))
    private val conversation = MutableStateFlow<ConversationEntity?>(null)
    private val contextUsage = MutableStateFlow<ContextUsageState?>(null)
    /** 当前 contextUsage 属于哪个会话：切会话/新话题时必须重置，否则会把上一个会话的用量带过去。 */
    private var contextUsageConversationId: Long? = null
    private val compaction = MutableStateFlow(false)
    private val skillsList = MutableStateFlow<List<SkillEntity>>(emptyList())
    private val modelDisplayName = MutableStateFlow("")
    private val availableModels = MutableStateFlow<List<ModelInfo>>(emptyList())
    private val providerSummaries = MutableStateFlow<List<ProviderSummary>>(emptyList())
    private var messagesJob: Job? = null

    @Suppress("UNCHECKED_CAST")
    val ui: StateFlow<ChatUiState> =
        combine(
            persisted, run, notice, conversation, contextUsage,
            appSettings, compaction, skillsList, modelDisplayName, availableModels,
            _activeId, runRegistry.running, permissionRequest, providerSummaries, _configRequired,
            _loadedThinking, _cancelling, _exportedFile,
        ) { args ->
            val persistedNow = args[0] as PersistedMessages
            val live = args[1] as LiveRunState?
            val n = args[2] as String?
            val conv = args[3] as ConversationEntity?
            val ctx = args[4] as ContextUsageState?
            val s = args[5] as AppSettings
            val compacting = args[6] as Boolean
            val skillEntities = args[7] as List<SkillEntity>
            val displayName = args[8] as String
            val models = args[9] as List<ModelInfo>
            val activeId = args[10] as Long?
            val runningSet = args[11] as Set<Long>
            val permissionNow = args[12] as PermissionRequest?
            val providersNow = args[13] as List<ProviderSummary>
            val configRequiredNow = args[14] as Boolean
            // 历史思考链路懒加载结果（点开思考卡时才有内容；不在消息行里，不参与每步重读）
            val loadedThinkingNow = args[15] as Map<Long, String>
            // Wave2-B：停止反馈 + 导出分享入口（UI 契约字段，勿改名）
            val cancellingNow = args[16] as Boolean
            val exportedFileNow = args[17] as String?
            // 运行状态是会话级的：只有「当前正在查看的会话」在跑才算运行中
            val isRunning = activeId != null && activeId in runningSet
            // 强度档位：官方 /models 声明优先，其次按模型族推断（未确认的模型也展示通用档位）
            val declared = models.firstOrNull { it.id == s.model }?.supportedEfforts.orEmpty()
            val efforts = com.mobileagent.llm.ModelCapabilities.effortsFor(s.model, declared)
            val effortSource = com.mobileagent.llm.ModelCapabilities.effortSource(s.model, declared)
            // 切会话门控：只有"消息属于当前会话"时才渲染，避免切换瞬间串会话。
            // 门控结果（渲染哪个会话）也进持久段缓存 key：换会话必须重算，绝不能复用上一会话的列表。
            val renderedConversationId =
                if (persistedNow.conversationId == activeId) persistedNow.conversationId else null
            ChatUiState(
                items = buildItems(
                    renderedConversationId,
                    if (renderedConversationId != null) persistedNow.messages else emptyList(),
                    live,
                    isRunning,
                    loadedThinkingNow,
                ),
                conversationId = activeId,
                running = isRunning,
                // 注意：这里只表示「已配置好、可发送」，不排除运行中——
                // 运行中发消息会进入排队（用户要求：运行中输入后按钮变回发送，点击即排队）
                canSend = s.configured,
                configured = s.configured,
                configRequired = configRequiredNow,
                notice = n,
                permissionRequest = permissionNow,
                title = conv?.title ?: "新对话",
                // 2026-10-30 用户反馈："点会话偶尔打开新对话" —— 实际是切会话的几百毫秒里
                // 元数据/消息还没加载，UI 先画了空会话（标题"新对话"+三步引导/未配置卡片）。
                conversationLoaded = conv != null,
                messagesLoaded = persistedNow.conversationId != null &&
                    persistedNow.conversationId == activeId,
                workspace = conv?.workspacePath,
                mode = ChatMode.fromId(conv?.mode),
                approvalMode = s.approvalMode,
                modelId = s.model,
                modelDisplay = displayName.ifBlank { s.model },
                effort = if (s.reasoningEffort in efforts) s.reasoningEffort else ReasoningEffort.DEFAULT,
                efforts = efforts,
                effortSource = effortSource,
                agentLevel = AgentLevels.resolveForConversation(conv?.agentLevel, s.agentLevel),
                availableModels = models,
                providers = providersNow,
                context = ctx,
                skills = skillEntities.filter { it.enabled }
                    .map { SkillSuggestion(it.name, it.description) },
                compacting = compacting,
                cancelling = cancellingNow,
                exportedFile = exportedFileNow,
            )
        }.stateIn(viewModelScope, SharingStarted.Eagerly, ChatUiState())

    /** 等待用户确认的高风险操作（危险命令/覆盖文件等）。 */
    val pendingApproval: StateFlow<com.mobileagent.tools.ApprovalGate.Pending?> = combine(
        _activeId,
        approvalGate.pendingByConversation,
    ) { id, all -> all[id] }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** 等待用户回答的问题（ask_user，计划模式确认等）。 */
    val pendingQuestion: StateFlow<com.mobileagent.tools.QuestionGate.Pending?> = combine(
        _activeId,
        questionGate.pendingByConversation,
    ) { id, all -> all[id] }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** 当前任务清单（todo_write 产生），展示在输入框上方。 */
    private val _todos = MutableStateFlow<List<TodoItem>>(emptyList())
    val todos: StateFlow<List<TodoItem>> = _todos

    /**
     * 计划模式产出的计划（非空 = 等用户确认「开始执行」）。
     * 2026-11-02 计划/目标模式改造：RunCoordinator 状态 → 输入框上方确认条。
     */
    data class PlanReadyUi(val goal: String, val steps: List<String>)
    private val _planReady = MutableStateFlow<PlanReadyUi?>(null)
    val planReady: StateFlow<PlanReadyUi?> = _planReady

    /**
     * 目标模式：输入框上方常驻条的数据（当前目标 + 计划进度）。
     * 目标文字优先级（2026-11-02 用户反馈：要显示"我输入的提示词"，不是模型改写的计划 goal）：
     *   用户编辑过的覆盖 > 该会话最近一条用户消息 > 计划文件里的 goal。
     * 没有计划时 progress 为 0/0（条上不显示进度）。
     */
    data class GoalUi(val text: String, val done: Int, val total: Int)
    private val _goal = MutableStateFlow<GoalUi?>(null)
    val goal: StateFlow<GoalUi?> = _goal

    // ---------- 输入框「✨ 优化提示词」（2026-11-02） ----------
    /** 正在请求改写（按钮显示转圈、避免重复点）。 */
    private val _promptOptimizing = MutableStateFlow(false)
    val promptOptimizing: StateFlow<Boolean> = _promptOptimizing

    /** 改写候选（非空 = 弹窗让用户确认；不自动替换输入框）。 */
    private val _promptSuggestion = MutableStateFlow<String?>(null)
    val promptSuggestion: StateFlow<String?> = _promptSuggestion

    /** 本次改写是否真的参考了上下文（最近对话/项目摘要）——UI 用来在弹窗里说明。 */
    private val _promptOptimizeUsedContext = MutableStateFlow(false)
    val promptOptimizeUsedContext: StateFlow<Boolean> = _promptOptimizeUsedContext

    /** 把当前输入改写成更清晰的提示词（失败保持原文并提示，不阻断发送）。 */
    fun optimizePrompt(text: String) {
        val source = text.trim()
        if (source.isEmpty() || _promptOptimizing.value) return
        _promptOptimizing.value = true
        viewModelScope.launch {
            // 用户明确要求（2026-11-03 第六轮）：优化提示词要参考当前会话/项目情况。
            // 只在本机生成有上限的摘要（最近 6 条消息 + 项目根目录/关键配置开头），不发送整个项目。
            val context = buildPromptOptimizeContext()
            _promptOptimizeUsedContext.value = context != null
            val result = runCatching { promptOptimizer.optimize(source, context) }.getOrNull()
            _promptOptimizing.value = false
            when {
                result == null -> notice.value =
                    "没拿到改写结果（模型可能在反问/拒答，或网络问题），原文已放回输入框，可以再点一次或换个模型"
                result == source -> notice.value = "模型认为原文已经够清楚，没有改写"
                else -> _promptSuggestion.value = result
            }
        }
    }

    /** 生成本次优化用的上下文摘要；没有历史/工作区时返回 null（退回只看当前输入）。 */
    private suspend fun buildPromptOptimizeContext(): String? {
        val snapshot = ui.value
        val workspace = snapshot.workspace?.takeIf { it.isNotBlank() }
        val fileSummary = if (workspace != null) {
            withContext(Dispatchers.IO) {
                runCatching { PromptContextBuilder.summarizeWorkspace(File(workspace)) }.getOrNull()
            }
        } else {
            null
        }
        return PromptContextBuilder.build(
            title = snapshot.title,
            workspace = workspace,
            messages = persisted.value.messages,
            fileSummary = fileSummary,
        )
    }

    /** 用户关掉优化结果弹窗（输入框保持原样）。 */
    fun dismissPromptSuggestion() {
        _promptSuggestion.value = null
    }

    /**
     * 「能做什么」功能目录里点了示例任务 → 放进输入框，用户确认后自己发送（2026-11-02）。
     * 由 ChatScreen 在每次进入页面时调用；取走即清，不自动发送。
     */
    fun applyPendingCapabilityIdea() {
        com.mobileagent.agent.CapabilityHandoff.take()?.let { text ->
            _draft.value = DraftMessage(text)
            notice.value = "已把示例任务放进输入框，确认后发送"
        }
    }

    /** 防止旧会话的异步读取结果覆盖新会话（与界面渲染同口径）。 */
    private var goalLoadToken = 0

    /** 最近一次读到的用户输入：用来判断"来了新消息"，从而作废旧的目标编辑覆盖。 */
    private var lastUserTextSeen: String? = null

    /** 读取当前会话的目标（磁盘 IO 放 IO 线程；旧 token 直接丢弃）。 */
    private fun refreshGoal() {
        val id = activeId ?: return
        val token = ++goalLoadToken
        val lastUser = persisted.value.messages
            .lastOrNull { it.role == "user" && it.content.isNotBlank() }
            ?.content?.trim()
        viewModelScope.launch {
            val (plan, override) = withContext(Dispatchers.IO) {
                val p = runCatching { com.mobileagent.agent.PlanStore.load(context, id) }.getOrNull()
                val o = runCatching { com.mobileagent.agent.GoalStore.load(context, id) }
                    .getOrNull()?.text?.trim()?.takeIf { it.isNotBlank() }
                p to o
            }
            if (token != goalLoadToken || activeId != id) return@launch
            val text = override
                ?: lastUser?.takeIf { it.isNotBlank() }
                ?: plan?.goal?.trim()?.takeIf { it.isNotBlank() }
            _goal.value = if (text == null && plan == null) {
                null
            } else {
                GoalUi(
                    text = text.orEmpty(),
                    done = plan?.steps?.count { it.status == "done" } ?: 0,
                    total = plan?.steps?.size ?: 0,
                )
            }
        }
    }

    /** 运行中排队的消息（参考 Claude Code / Cursor：运行中继续输入会排队，可撤回）。 */
    private val _queued = MutableStateFlow<List<QueuedMessage>>(emptyList())
    val queued: StateFlow<List<QueuedMessage>> = _queued

    /** 运行状态文案（运行中替换输入框显示）。 */
    private val _runningStatus = MutableStateFlow("准备中…")
    val runningStatus: StateFlow<String> = _runningStatus

    /** 内置离线语音识别状态（Listening / Downloading / NeedsModel / Failed）。 */
    val voiceState: StateFlow<com.mobileagent.voice.VoiceInputController.State> = voiceController.state

    /** 实时录音振幅（0..1），驱动输入框里的波形动画。 */
    val voiceAmplitude: StateFlow<Float> = voiceController.amplitude

    // ---------------- 回答朗读（系统 TTS，2026-11-11） ----------------

    /** 是否正在朗读（UI 用它切换"朗读/停止"图标）。 */
    val ttsSpeaking: StateFlow<Boolean> = ttsController.speaking

    /** 设备是否有可用 TTS 引擎（没有就不显示朗读按钮，避免点了没反应）。 */
    val ttsAvailable: StateFlow<Boolean> = ttsController.available

    /** 朗读一段回答（内部会清理 Markdown 并分段）。 */
    fun speak(text: String) = ttsController.speak(text)

    fun stopSpeaking() = ttsController.stop()

    /**
     * 一句话识别完成（seq 去重；UI 把文本追加进输入框后调用 [consumeVoiceFinal]）。
     *
     * Wave2-B：以前直接暴露 VoiceInputController.finalText，识别结果永远留在 StateFlow 里 →
     * 离开聊天页再回来（LaunchedEffect 重新跑）会把上一段语音重复追加进输入框。
     * 现在改成"待消费"的镜像：UI 追加后调用 consumeVoiceFinal() 清空；会话切换/超时也会自动清。
     */
    private val _voiceFinal = MutableStateFlow<Pair<Int, String>?>(null)
    val voiceFinal: StateFlow<Pair<Int, String>?> = _voiceFinal

    /** 已被消费/丢弃的语音 seq：比它旧的结果不再投递。 */
    private var voiceConsumedSeq = 0

    /** 语音去重：同一段文本在短时间内重复投递（Vosk onResult/onFinalResult 双回调）只追加一次。 */
    private var voiceLastText: String? = null
    private var voiceLastAt: Long = 0L

    /** 语音结果自动清理任务（避免 UI 忘了消费时永久残留）。 */
    private var voiceClearJob: Job? = null

    /** UI 把语音文本追加进输入框后必须调用：清空 pending，避免回页面重复注入。 */
    fun consumeVoiceFinal(seq: Int? = null) {
        val current = _voiceFinal.value ?: return
        voiceConsumedSeq = maxOf(voiceConsumedSeq, seq ?: current.first)
        voiceClearJob?.cancel()
        voiceClearJob = null
        _voiceFinal.value = null
    }

    private fun scheduleVoiceAutoClear(pending: Pair<Int, String>) {
        voiceClearJob?.cancel()
        voiceClearJob = viewModelScope.launch {
            delay(VOICE_PENDING_TTL_MS)
            if (_voiceFinal.value === pending) {
                voiceConsumedSeq = maxOf(voiceConsumedSeq, pending.first)
                _voiceFinal.value = null
            }
        }
    }

    /** 切会话/离开时丢弃未被消费的语音结果（它属于上一个会话的输入框）。 */
    private fun discardVoicePending() {
        val pending = _voiceFinal.value ?: return
        voiceConsumedSeq = maxOf(voiceConsumedSeq, pending.first)
        voiceClearJob?.cancel()
        voiceClearJob = null
        _voiceFinal.value = null
    }

    fun startVoiceInput() = voiceController.start()

    fun stopVoice() = voiceController.stop()

    fun downloadVoiceModel() = voiceController.downloadModel()

    /**
     * 「编辑重发」回填到输入框的草稿（文本 + 原消息附件）。
     * UI 消费后调用 [consumeDraft]；请 append 到用户已输入的草稿，不要直接覆盖（Wave2-B 契约）。
     */
    private val _draft = MutableStateFlow<DraftMessage?>(null)
    val draft: StateFlow<DraftMessage?> = _draft

    /** 编辑排队消息时整条恢复（文本 + 附件），UI 消费后置空。 */
    private val _restoreQueued = MutableStateFlow<QueuedMessage?>(null)
    val restoreQueued: StateFlow<QueuedMessage?> = _restoreQueued

    fun consumeRestoredQueued() {
        _restoreQueued.value = null
    }

    init {
        // 开箱向导完成页点过示例任务 → 把它放进输入框（取走即清）
        setupHandoff.take()?.let { _draft.value = DraftMessage(it) }
        // 朗读语速跟随设置（用户在设置页改完立刻生效，不用重进聊天页）
        viewModelScope.launch {
            settings.settings.collect { ttsController.setRate(it.ttsSpeechRate) }
        }
        // 进聊天页先确认设备有没有语音引擎（没有就不显示朗读按钮，避免"点了没反应"）
        ttsController.refreshAvailability()
        // 语音识别结果：先进入 pending，UI 追加后消费；会话切换/超时自动清理（防重复注入）
        viewModelScope.launch {
            voiceController.finalText.collect { incoming ->
                if (VoicePending.shouldDeliver(incoming, voiceConsumedSeq)) {
                    val pending = incoming ?: return@collect
                    val now = System.currentTimeMillis()
                    if (VoicePending.isRepeatedText(pending.second, voiceLastText, voiceLastAt, now)) {
                        // 同一句被 onResult/onFinalResult 回调两次：记已消费但不再投递，避免输入框重复追加
                        voiceConsumedSeq = maxOf(voiceConsumedSeq, pending.first)
                        return@collect
                    }
                    voiceLastText = pending.second
                    voiceLastAt = now
                    _voiceFinal.value = pending
                    scheduleVoiceAutoClear(pending)
                }
            }
        }
        // 运行时缺权限的弹窗（用户要求：不要开箱强制开，任务真的需要时再说明原因申请；
        // 只在工具真实失败时由工具层上报，同类每轮去重）
        PermissionRequestNotice.pending?.let { permissionRequest.value = it }
        viewModelScope.launch {
            PermissionRequestNotice.requests.collect { request -> permissionRequest.value = request }
        }
        viewModelScope.launch {
            AgentAccessibilityService.connected.collect { connected ->
                // 用户去把无障碍开了 → 屏幕控制类提示自然消失
                if (connected && permissionRequest.value?.kind == com.mobileagent.service.PermissionKind.SCREEN_CONTROL) {
                    permissionRequest.value = null
                    PermissionRequestNotice.consume()
                }
            }
        }
        viewModelScope.launch {
            settings.settings.collect { s ->
                val changed = appSettings.value.model != s.model || appSettings.value.providerId != s.providerId
                appSettings.value = s
                // 用户在设置里补齐了 Key/地址后，之前点发送弹的"需要先配置"要立刻收掉；
                // 否则用户回到原话题还看到旧弹窗，以为配置没生效。
                if (s.configured) _configRequired.value = false
                if (changed || modelDisplayName.value.isBlank()) {
                    refreshModelMeta(s)
                    // 2026-11-05（用户反馈"旧话题占用 80% 却不压缩"）：上下文窗口是**按当前模型**
                    // 算出来的。切话题/切模型后用量条必须按新窗口重算，否则圆环会拿上一个模型的
                    // 窗口算百分比（和压缩判断的口径对不上）。
                    refreshMeta()
                }
                // 话题模型隔离：全局默认变了（例如设置页配置中转站）时，把当前话题拉回它自己的选择
                activeId?.let { id -> runCatching { applyConversationModel(id) } }
            }
        }
        viewModelScope.launch { skills.skills().collect { skillsList.value = it } }
        // 运行状态镜像：数据源是应用级 RunCoordinator（切页/切会话都不影响任务本身）
        viewModelScope.launch {
            settings.activeConversationId
                .map { conversations.ensureConversation(it) }
                .distinctUntilChanged()
                .flatMapLatest { id -> runCoordinator.state(id) }
                .collect { mirrorRunState(it) }
        }
        viewModelScope.launch {
            runCoordinator.restoredQueueItem.collect { _restoreQueued.value = it.item }
        }
        viewModelScope.launch {
            // 任务收尾后刷新用量/条数（清单与实时视图由镜像清空）
            runCoordinator.completions.collect { done ->
                if (done.conversationId == activeId) {
                    refreshMeta()
                    refreshRollback()
                    // 正常收尾后日志已 completed，不会再提示；但不要无条件置空：
                    // 进程被杀后如果又收到旧的 completion 回调，这里重算才不会误清续跑提示。
                    _pendingResume.value = withContext(Dispatchers.IO) {
                        RunJournalStore.unfinished(context, done.conversationId)
                    }
                }
            }
        }
        viewModelScope.launch {
            settings.activeConversationId.collect { id ->
                val resolved = conversations.ensureConversation(id)
                if (resolved != id) settings.setActiveConversation(resolved)
                activeId = resolved
                _activeId.value = resolved
                // 2026-10-27 用户 bug：在 A 会话聊天时点 + 新建话题，底部仍显示 A 的
                // "上下文 4% · 缓存 100% · 312.9k tok"。根因是 contextUsage 是单例 StateFlow，
                // 切会话时没重置，refreshMeta 还拿上一个会话的 prev 取 max → 用量泄漏。
                // 正确口径：用量严格按会话隔离；切到新会话先清空，等它自己的消息/用量产生。
                if (contextUsageConversationId != resolved) {
                    contextUsageConversationId = resolved
                    contextUsage.value = null
                    lastUsageKey = ""
                }
                // 语音结果只属于录制它时的会话：切走即丢弃（否则回到聊天页会重复追加）
                discardVoicePending()
                // 导出分享弹窗也不该跨会话残留
                _exportedFile.value = null
                _editResendFollowingCount.value = null
                // 告诉运行层「用户正在看这个会话」（决定任务完成时要不要提醒）
                viewing.set(resolved)
                // 切换/新建会话：状态整体切到该会话自己的（后台仍在跑的会话保留它的实时内容）
                mirroredRunning = false
                // 压缩中标记也按会话重置，否则切回来会把上一个会话的"压缩结束"当成刚发生
                mirroredCompacting = false
                // P0.3：交付卡片按会话隔离——先清空，再异步读该会话自己的（读事件是 IO）。
                clearTurnArtifacts()
                mirrorRunState(runCoordinator.state(resolved).value)
                runRegistry.clearUnseen(resolved)
                messagesJob?.cancel()
                // 先清空消息：避免切换瞬间把上一个会话的消息画在新会话上（串会话的一帧）
                persisted.value = PersistedMessages(null, emptyList())
                // 目标条：切会话先清目标与"已见用户输入"，避免上一会话的目标闪一下/覆盖新会话。
                _goal.value = null
                lastUserTextSeen = null
                refreshGoal()
                messagesJob = launch {
                    conversations.messageRows(resolved).collect { msgs ->
                        // 迟到的旧订阅不得污染当前会话
                        if (activeId != resolved) return@collect
                        persisted.value = PersistedMessages(resolved, msgs)
                        // 2026-11-02：目标条文字取"用户自己输入的提示词"；用户发来新消息 = 新目标，
                        // 清掉上次「编辑目标」的覆盖并立刻刷新（不等计划生成）。
                        val lastUser = msgs.lastOrNull { it.role == "user" && it.content.isNotBlank() }
                            ?.content?.trim().orEmpty()
                        if (lastUser != lastUserTextSeen) {
                            val firstSeen = lastUserTextSeen == null
                            lastUserTextSeen = lastUser
                            if (!firstSeen && lastUser.isNotEmpty()) {
                                runCatching { com.mobileagent.agent.GoalStore.clear(context, resolved) }
                            }
                            refreshGoal()
                        }
                        // 2026-10-19 真机反馈：新会话第一轮运行时，refreshMeta 在消息落库前执行，
                        // 「消息条数」会一直停在 0（底部状态条和上下文弹窗都是 0），直到任务结束才刷新。
                        // 这里随着消息流实时更新条数，至少保证 UI 与已落库消息一致。
                        val base = contextUsage.value
                            ?: ContextUsageState(null, 0, 0, msgs.size, false)
                        contextUsage.value = base.copy(messageCount = msgs.size)
                        // 空闲时同步会话元数据（标题/工作区/模式可能被其他入口改动）。
                        // 注意：不从历史消息恢复任务清单——重启后 Agent 并没有在跑任何任务，
                        // 把旧清单连转圈一起摆出来只会让人困惑（用户反馈的 bug）。
                        if (run.value == null) {
                            conversations.getConversation(resolved)?.let { conversation.value = it }
                        }
                    }
                }
                refreshMeta()
                // P0.3：切换/重启后恢复该会话最近一轮的交付卡片（内存为空时读会话事件，异步）。
                refreshTurnArtifacts(resolved)
                // 断点续跑提示：只有"当前会话没在跑、但日志仍是 running"才提示（进程被杀）。
                _pendingResume.value = if (runCoordinator.isRunning(resolved)) {
                    null
                } else {
                    withContext(Dispatchers.IO) { RunJournalStore.unfinished(context, resolved) }
                }
                // 切会话时同步刷新「本轮可回滚」提示（只显示当前会话的）
                refreshRollback()
                // 切到该话题时恢复它自己的模型选择（只影响运行配置，不动别的会话）
                runCatching { applyConversationModel(resolved) }
                // 该话题自己的执行模式（老话题没记录 → 用当前全局默认补一次，之后互不影响）
                runCatching { ensureConversationLevel(resolved) }
                // 系统分享/划词进来的一段文字、或会话列表「试试这样说」示例：放进输入框，用户自己确认后发送
                shareHandoff.take()?.let { shared ->
                    _draft.value = DraftMessage(shared)
                    notice.value = "已把这段文字放进输入框，确认后发送"
                }
                // 桌面快捷方式「语音提问」：进页面后自动开始一次录音（权限/模型缺失由现有流程提示）
                if (com.mobileagent.agent.ShortcutEntry.consumeVoice()) {
                    runCatching { voiceController.start() }
                }
                // 「看屏幕」：透明捕获页截完图交过来 → 直接带图提问（用户点一下就该出结果）
                com.mobileagent.agent.LookScreenHandoff.take()?.let { shot ->
                    val b64 = encodeImageFile(shot)
                    if (b64 != null) {
                        send(
                            "看看我现在屏幕上是什么：先用一句话说明这是什么界面；" +
                                "如果一眼能看出用户想做什么，直接问一句要不要我帮忙。",
                            listOf(b64),
                        )
                    } else {
                        notice.value = "截屏读取失败，可以改用输入框里的「+ → 上传图片」。"
                    }
                }
            }
        }
    }

    // ---------- 对外动作 ----------

    fun send(
        text: String,
        imagesBase64: List<String> = emptyList(),
        files: List<FileAttachment> = emptyList(),
        answeringQuestion: com.mobileagent.tools.QuestionGate.Pending? = null,
    ): Boolean {
        val id = activeId ?: return false
        val trimmed = text.trim()

        // 回答必须绑定用户实际看到的问题，不能把旧 UI 的输入提交给刚替换的新问题。
        if (answeringQuestion != null) {
            if (imagesBase64.isNotEmpty() || files.isNotEmpty()) {
                notice.value = "回答问题时暂不支持附件，请先移除附件再发送"
                return false
            }
            if (trimmed.isEmpty()) return false
            return answerQuestion(answeringQuestion, trimmed)
        }
        if (questionGate.pendingByConversation.value[id] != null) {
            notice.value = "问题已更新，请查看当前问题后重新回答"
            return false
        }
        if (trimmed.isEmpty() && imagesBase64.isEmpty() && files.isEmpty()) return false

        if (!appSettings.value.configured) {
            // 明确告诉用户"必须配置 AI 服务"，并用弹窗（不是一闪而过的 snackbar）；
            // 不配置就用不了对话/任务，这是硬前提，不是可选引导。
            _configRequired.value = true
            notice.value = null
            return false
        }
        // 云端规则没就绪时不能开跑：否则模型会在没有规则正文的情况下乱做（旧版全屏门禁的替代点）。
        // 这里只拦「聊天/任务」这一个入口，设置、历史会话等本地功能不再被遮住。
        if (!contentSync.promptReady.value) {
            notice.value = "云端内容还没准备好：请检查网络后点聊天页顶部的「重试」。设置和历史会话可以正常使用。"
            return false
        }
        notice.value = null
        if (_pendingPlan.value != null) {
            notice.value = "还有一份计划待确认，请先选择「按计划执行」或「直接执行」"
            return false
        }
        // ---- Wave2-B：防重复发送（双击/连点） ----
        // 1) 某个会先 stopAndJoin / 改消息的动作（重试/继续/编辑重发）还没收尾 → 拒绝；
        // 2) 任务正在停止中 → 拒绝，等它真正收尾（否则新消息会落在"停止竞态"里）；
        // 3) 同一会话 1 秒内重复提交完全相同的内容 → 当作误触，只接受第一次。
        if (actions.isBusy(id)) {
            notice.value = "上一步操作还在进行，请稍候再发送"
            return false
        }
        if (runCoordinator.isCancelling(id)) {
            notice.value = "正在停止当前任务，请稍候再发送"
            return false
        }
        if (!duplicateSend.shouldAccept(sendFingerprint(id, trimmed, imagesBase64, files), System.currentTimeMillis())) {
            notice.value = "消息已发送，请勿重复点击"
            return false
        }
        // 复杂任务先给 3 步计划确认（简单任务绝不弹，避免"磨叽"回来）
        // 2026-10-24 用户反馈：自动计划卡没有意义（模型常把它写成安全拒答/废话，
        // 还多一步确认、消耗一次额外模型调用）→ 默认关闭；复杂规划交给「计划模式」。
        val shouldPlan = false
        if (shouldPlan) {
            _pendingPlan.value = PlanProposal(
                conversationId = id,
                originalText = trimmed,
                images = imagesBase64,
                files = files,
                loading = true,
            )
            viewModelScope.launch {
                val steps = taskPlanner.plan(trimmed)
                val current = _pendingPlan.value
                if (current == null || current.conversationId != id) return@launch
                if (steps.isEmpty()) {
                    // 计划生成失败/太简单：不拦任务，直接跑
                    _pendingPlan.value = null
                    runCoordinator.send(id, trimmed, imagesBase64, files)
                } else {
                    _pendingPlan.value = current.copy(steps = steps, loading = false)
                }
            }
            return true
        }
        // 该话题已在运行 → 进入它自己的队列；否则立刻开跑。
        // 执行完全交给应用级 RunCoordinator：任务生命周期与界面页面无关。
        _pendingResume.value = null
        RunJournalStore.dismiss(context, id)
        runCoordinator.send(id, trimmed, imagesBase64, files)
        return true
    }

    /** 断点续跑：把中断的任务从第 N 步继续（不重做已完成部分）。 */
    fun resumeInterruptedRun(): Boolean {
        val journal = _pendingResume.value ?: return false
        if (runCoordinator.isRunning(journal.conversationId)) return false
        RunJournalStore.dismiss(context, journal.conversationId)
        _pendingResume.value = null
        return send(
            "继续上一次被中断的任务（运行到第 ${journal.step} 步时被中断）。" +
                "先查看当前 todo/notes 和最近产物，从断点继续，不要重做已完成部分。",
        )
    }

    /** 忽略上次中断的任务：删掉续跑日志，不再提示。 */
    fun dismissResume() {
        val id = activeId ?: return
        RunJournalStore.dismiss(context, id)
        _pendingResume.value = null
        notice.value = "已忽略上次中断的任务"
    }

    /** 计划卡片按钮：按计划执行 / 直接执行。 */
    fun confirmPlan(usePlan: Boolean) {
        val p = _pendingPlan.value ?: return
        _pendingPlan.value = null
        val text = if (usePlan && p.steps.isNotEmpty()) {
            buildString {
                append(p.originalText)
                append("\n\n按以下计划执行：\n")
                p.steps.forEachIndexed { i, step -> append(i + 1).append(". ").append(step).append('\n') }
            }
        } else {
            p.originalText
        }
        runCoordinator.send(p.conversationId, text, p.images, p.files)
    }

    /** 多选删除：先停掉当前任务，再按 id 删除；被引用的消息若被删则一并清空引用。 */
    fun deleteMessages(ids: Collection<Long>) {
        val id = activeId ?: return
        val target = ids.filter { it > 0L }.distinct()
        if (target.isEmpty()) return
        if (!actions.tryBegin(id)) {
            notice.value = "上一步操作还在进行，请稍候"
            return
        }
        viewModelScope.launch {
            try {
                runCoordinator.stopAndJoin(id)
                conversations.deleteMessagesByIds(id, target)
                // 删除后同一内容重新发送不应该被"连点去重"误拦
                duplicateSend.reset()
            } finally {
                actions.finish(id)
            }
        }
    }

    /** 撤回一条排队中的消息。 */
    fun removeQueued(index: Int) {
        activeId?.let { runCoordinator.removeQueued(it, index) }
    }

    /** 运行中「方向不对」快捷纠正：一句话插入当前任务（不打断正在跑的工具）。 */
    fun correctDirection(text: String): Boolean {
        val id = activeId ?: return false
        return runCoordinator.steer(id, text)
    }

    /** 引导：不打断当前任务，把这条消息插进正在跑的任务（对齐 Codex 的 steering）。 */
    fun guideQueued(index: Int) {
        activeId?.let { runCoordinator.guideQueued(it, index) }
    }

    /** 立即发送某条排队消息：打断当前任务，把它作为下一条立刻执行。 */
    fun sendQueuedNow(index: Int) {
        activeId?.let { runCoordinator.sendQueuedNow(it, index) }
    }

    /** 编辑一条排队消息：整条（含附件）放回输入框。 */
    fun editQueued(index: Int) {
        activeId?.let { runCoordinator.editQueued(it, index) }
    }

    /**
     * 「编辑重发」：删除这条用户消息及其之后的所有消息，并把原文**+附件**放回输入框。
     * 运行中同样可用——会先停掉当前任务（对应 Codex 的「回退并改写」），并给出明确提示。
     *
     * Wave2-B 契约：回填 [DraftMessage]（text/images/files）；UI 负责 append 到用户草稿。
     */
    fun editAndResend(messageId: Long) {
        val id = activeId ?: return
        if (!actions.tryBegin(id)) {
            notice.value = "上一步操作还在进行，请稍候"
            return
        }
        viewModelScope.launch {
            try {
                val target = conversations.listMessages(id).firstOrNull { it.id == messageId }
                if (target == null || target.role != MessageRole.USER) return@launch
                val running = runRegistry.isRunning(id) || runCoordinator.isCancelling(id)
                if (running && activeId == id) notice.value = "正在停止当前任务并回退消息…"
                // 运行中：先停掉该话题当前任务（含挂起的审批/提问）并等它真正收尾，避免与回退竞争
                runCoordinator.stopAndJoin(id)
                // R4-P1 跨会话门控：用户已切走就整体取消（在删除之前判断，避免删了消息又不回填草稿）
                if (activeId != id) {
                    notice.value = "已切换会话，编辑重发已取消（原消息未删除）"
                    return@launch
                }
                conversations.deleteFrom(id, messageId)
                duplicateSend.reset()
                _editResendFollowingCount.value = null
                _draft.value = DraftMessage(
                    text = target.content,
                    images = com.mobileagent.data.repo.MessageAttachments.parseImages(target.attachmentsJson),
                    files = com.mobileagent.data.repo.MessageAttachments.parseFiles(target.attachmentsJson),
                )
                if (running) notice.value = "已停止当前任务；原消息与附件已放回输入框"
                refreshMeta()
            } finally {
                actions.finish(id)
            }
        }
    }

    /** UI 取走草稿后调用，避免重复回填。 */
    fun consumeDraft() {
        _draft.value = null
    }

    /**
     * 编辑重发确认框用：查真实 DB 条数（`id > messageId`），替代"展示条目数"的估算。
     * UI 在弹确认框前调用；[editResendFollowingCount] 消费后调用 [consumeEditResendFollowingCount]。
     */
    fun requestEditResendCount(messageId: Long) {
        val id = activeId ?: return
        viewModelScope.launch {
            _editResendFollowingCount.value = runCatching {
                conversations.countMessagesAfter(id, messageId)
            }.getOrNull()
        }
    }

    fun consumeEditResendFollowingCount() {
        _editResendFollowingCount.value = null
    }

    /**
     * 停止：立即给 UI 一个"正在停止"的反馈（Wave2-B 契约 `ChatUiState.cancelling`），
     * 真实状态由 mirrorRunState 镜像 ConversationRunState.cancelling。
     */
    fun stop() {
        val id = activeId ?: return
        if (runCoordinator.isCancelling(id)) {
            notice.value = "正在停止，请稍候…"
            return
        }
        if (runRegistry.isRunning(id)) {
            // 立即反馈（run 状态镜像到达前，按钮就能变成"正在停止…"）
            _cancelling.value = true
            // 2026-10-31 真机复现：长任务输出很多之后点"暂停"，整个 App 卡死。
            // 原因：runCoordinator.stop() 会取 SessionTaskController 的锁，而任务收尾/队列写入
            // 可能正持有该锁；在主线程同步调用就会把 UI 卡住。停止动作移到后台线程，UI 先响应。
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { runCoordinator.stop(id) }
            }
            // 兜底：极端竞态下若任务恰在此刻收尾、镜像已发过 running=false，
            // 避免按钮永远卡在"停止中"（3 秒后确认既没在跑也没在取消就复位）。
            viewModelScope.launch {
                delay(3_000)
                // R4-P1：只在仍停留在同一会话时复位，避免把另一个会话的 cancelling 误清
                if (activeId == id && !runRegistry.isRunning(id) && !runCoordinator.isCancelling(id)) {
                    _cancelling.value = false
                }
            }
        } else {
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { runCoordinator.stop(id) }
            }
        }
    }

    /**
     * 失败后重试（整段重来）：删掉最后一条用户消息及其后的所有消息，用**原文与附件**重新发送。
     * 与「编辑重发」的区别：不改内容、也不用用户再点一次发送；失败后一键重来。
     *
     * 注意：这里**会重新执行工具**（可能产生重复副作用/重复计费），UI 文案需说明。
     */
    fun retryLast() {
        val id = activeId ?: return
        if (runRegistry.isRunning(id) || runCoordinator.isCancelling(id)) {
            notice.value = "任务还在运行，请先停止后再重试"
            return
        }
        if (!actions.tryBegin(id)) {
            notice.value = "上一步操作还在进行，请稍候"
            return
        }
        viewModelScope.launch {
            try {
                val msgs = conversations.listMessages(id)
                val lastUser = msgs.lastOrNull { it.role == MessageRole.USER } ?: return@launch
                runCoordinator.stopAndJoin(id)
                // R4-P1：切走了就取消（在删除之前判断，避免删了消息却不重发造成丢失）
                if (activeId != id) {
                    notice.value = "已切换会话，重试已取消（原消息未删除）"
                    return@launch
                }
                conversations.deleteFrom(id, lastUser.id)
                duplicateSend.reset()
                val images = com.mobileagent.data.repo.MessageAttachments.parseImages(lastUser.attachmentsJson)
                val files = com.mobileagent.data.repo.MessageAttachments.parseFiles(lastUser.attachmentsJson)
                if (lastUser.content.isBlank() && images.isEmpty() && files.isEmpty()) return@launch
                notice.value = "已整段重来：会重新执行工具，可能重复写入/重复计费"
                runCoordinator.send(id, lastUser.content, images, files)
                refreshMeta()
            } finally {
                actions.finish(id)
            }
        }
    }

    /**
     * 错误卡「换渠道重试」（2026-11-16 体验批次 2）：当前渠道报错时，一键切到下一个
     * **已配置**的其他渠道再整段重来；没配其他渠道时明确告诉用户去哪加，而不是静默无反应。
     */
    fun switchChannelAndRetry() {
        val id = activeId
        if (id != null && (runRegistry.isRunning(id) || runCoordinator.isCancelling(id))) {
            notice.value = "任务还在运行，请先停止后再试"
            return
        }
        viewModelScope.launch {
            val routes = runCatching { settings.failoverRoutes() }.getOrDefault(emptyList())
            val current = settings.settings.first().providerId
            val next = routes.firstOrNull { it.providerId != current }?.providerId
            if (next == null) {
                notice.value = "没有配置其他可用渠道：到「我的 → 模型与渠道」再添加一家，失败时就能一键换渠道重试"
                return@launch
            }
            settings.switchProvider(next)
            val label = routes.firstOrNull { it.providerId == next }?.label ?: next
            notice.value = "已切换到 $label，整段重来（会重新执行工具）"
            retryLast()
        }
    }

    /**
     * 网络中断后的「继续生成」：不删任何消息，把一条明确的续写请求作为用户消息发出去，
     * 让模型基于已保留的半截回答从断点接着写（用户反馈：不要每次波动都从头重写）。
     *
     * Wave2-B：把上一次中断的**原因**一并带进续写请求（ERROR 消息不进模型上下文，
     * 否则模型不知道上次为什么断，容易重复踩同一个坑）。
     */
    fun continueLast() {
        val id = activeId ?: return
        if (runRegistry.isRunning(id) || runCoordinator.isCancelling(id)) {
            notice.value = "任务还在运行，请稍候再继续"
            return
        }
        if (!actions.tryBegin(id)) {
            notice.value = "上一步操作还在进行，请稍候"
            return
        }
        viewModelScope.launch {
            try {
                val lastError = conversations.listMessages(id)
                    .lastOrNull { it.role == MessageRole.ERROR }
                    ?.content
                    ?.takeIf { it.isNotBlank() }
                if (activeId != id) return@launch
                val text = buildString {
                    append("继续刚才中断的回答：从中断处接着写，不要重复已经生成过的内容。")
                    continuationReason(lastError)?.let { reason ->
                        append("\n\n上次中断原因：").append(reason)
                    }
                }
                runCoordinator.send(id, text, emptyList(), emptyList())
                refreshMeta()
            } finally {
                actions.finish(id)
            }
        }
    }

    fun approveTool(pending: com.mobileagent.tools.ApprovalGate.Pending) =
        approvalGate.approve(pending.conversationId, pending.id)

    /**
     * 「允许」+「以后这类不再问」：先把规则写进 permissions.txt，再放行。
     *
     * 这是规则表的入口 —— 用户点一次就攒下一条规则，之后同类操作不再打扰。
     * **不提供"记住拒绝"**：拒绝一次通常只说明"这一次后果不合适"，
     * 不代表"这类永远不做"；要永不许，去 permissions.txt 写 deny（那里更明确）。
     */
    fun approveToolAndRemember(pending: com.mobileagent.tools.ApprovalGate.Pending) {
        viewModelScope.launch {
            if (!approvalGate.approveAndRemember(pending.conversationId, pending.id)) {
                notice.value = if (approvalGate.pendingByConversation.value[pending.conversationId]?.id == pending.id) {
                    "未能保存权限规则，操作尚未执行；请重试，或仅允许这一次"
                } else {
                    "这条审批已经结束或更新，请查看当前请求"
                }
            }
        }
    }

    fun rejectTool(pending: com.mobileagent.tools.ApprovalGate.Pending) =
        approvalGate.reject(pending.conversationId, pending.id)

    /** 拒绝并附一句说明（为什么拒绝/希望怎么改）；模型会按这句话调整方案。 */
    fun rejectToolWithNote(
        pending: com.mobileagent.tools.ApprovalGate.Pending,
        note: String,
    ): Boolean = approvalGate.rejectWithNote(note, pending.conversationId, pending.id)

    /** 用户点选了 ask_user 的某个选项；也可以不点，直接在输入框自由作答。 */
    fun answerQuestion(pending: com.mobileagent.tools.QuestionGate.Pending, label: String): Boolean {
        val accepted = questionGate.answer(label, pending.conversationId, pending.id)
        // 2026-11-02 计划模式：用户在计划确认卡上点了某个选项 = 计划已确认。
        // 放行本轮剩余步骤的写操作（ToolRegistry 读 planConfirmed），避免"确认了却还写不了文件"。
        if (accepted && ui.value.mode == ChatMode.PLAN) {
            runCatching { runCoordinator.markPlanConfirmed(pending.conversationId) }
        }
        notice.value = if (accepted) null else "这个问题已经结束或更新，请查看当前问题"
        return accepted
    }

    fun newConversation(workspacePath: String? = null) {
        viewModelScope.launch {
            // 新话题继承创建时的全局默认（之后设置页再改全局也不会改它）：
            // 由 ConversationRepository.createConversation 统一写入，这里不再重复写。
            val id = conversations.createConversation(workspacePath = workspacePath)
            settings.setActiveConversation(id)
            notice.value = null
        }
    }

    fun switchConversation(id: Long) {
        viewModelScope.launch { settings.setActiveConversation(id) }
    }

    // ---------- 任务级回滚（本轮改动） ----------

    /** 刷新「本轮可回滚」摘要（切会话、任务结束、回滚后都要调用）。 */
    fun refreshRollback() {
        val id = activeId ?: return
        // 2026-11-10 性能：summarize 会遍历检查点目录做文件 IO。旧实现直接在 Main 上跑，
        // 切会话/任务结束时会顶掉一帧；改为 IO + 结果回到主线程，且用 activeId 防串会话。
        viewModelScope.launch {
            val info = withContext(Dispatchers.IO) {
                runCatching {
                    com.mobileagent.checkpoint.RunCheckpointStore.summarize(context, id)
                }.getOrNull()
            }
            if (activeId == id) _rollbackInfo.value = info
        }
    }

    /**
     * 单文件回滚（工具卡 diff 里的「回滚此文件」）。
     *
     * path 可能是 diff 里的工作区相对路径，也可能是绝对路径；相对路径按
     * 当前会话工作区 / KAI 家目录解析后再去检查点清单里找。
     */
    fun rollbackFile(path: String) {
        val id = activeId ?: return
        val trimmed = path.trim()
        if (trimmed.isBlank()) return
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val raw = java.io.File(trimmed)
                val base = conversation.value?.workspacePath
                    ?.takeIf { it.isNotBlank() }
                    ?: com.mobileagent.data.repo.KaiHome.base(context).absolutePath
                val target = if (raw.isAbsolute) raw else java.io.File(base, trimmed)
                runCatching {
                    com.mobileagent.checkpoint.RunCheckpointStore.rollbackFile(
                        context,
                        id,
                        target.absolutePath,
                    )
                }.getOrNull()
            }
            refreshRollback()
            notice.value = result?.describe() ?: "没有找到这个文件的回滚检查点"
        }
    }

    /** 只回滚文件：覆盖过的写回原内容，本轮新建的删掉。 */
    fun rollbackFilesOnly() {
        val id = activeId ?: return
        val info = _rollbackInfo.value ?: return
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { com.mobileagent.checkpoint.RunCheckpointStore.rollbackFiles(context, id) }.getOrNull()
            }
            runCatching { com.mobileagent.checkpoint.RunCheckpointStore.markRolledBack(context, id, info.runId) }
            refreshRollback()
            notice.value = result?.describe() ?: "没有可回滚的文件（本轮可能只跑了 shell 命令）"
        }
    }

    /** 只回滚对话：删掉本轮产生的消息，保留用户那条（可直接改完重发）。 */
    fun rollbackConversationOnly() {
        val id = activeId ?: return
        val info = _rollbackInfo.value ?: return
        if (!actions.tryBegin(id)) {
            notice.value = "上一步操作还在进行，请稍候"
            return
        }
        viewModelScope.launch {
            try {
                runCatching { conversations.deleteFrom(id, info.lastMessageIdBefore + 1) }
                duplicateSend.reset()
                runCatching { com.mobileagent.checkpoint.RunCheckpointStore.markRolledBack(context, id, info.runId) }
                refreshRollback()
                if (activeId == id) notice.value = "已删除本轮产生的消息；你的原话还在，可以直接重新发送"
            } finally {
                actions.finish(id)
            }
        }
    }

    /** 文件和对话一起回滚。 */
    fun rollbackBoth() {
        val id = activeId ?: return
        val info = _rollbackInfo.value ?: return
        if (!actions.tryBegin(id)) {
            notice.value = "上一步操作还在进行，请稍候"
            return
        }
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    runCatching { com.mobileagent.checkpoint.RunCheckpointStore.rollbackFiles(context, id) }.getOrNull()
                }
                runCatching { conversations.deleteFrom(id, info.lastMessageIdBefore + 1) }
                duplicateSend.reset()
                runCatching { com.mobileagent.checkpoint.RunCheckpointStore.markRolledBack(context, id, info.runId) }
                refreshRollback()
                if (activeId == id) notice.value = (result?.describe() ?: "没有文件需要回滚") + "；本轮消息已删除，可重新发送"
            } finally {
                actions.finish(id)
            }
        }
    }

    /** 用户不打算回滚：收起提示（清单标记为已处理，不再打扰）。 */
    fun dismissRollback() {
        val id = activeId ?: return
        val info = _rollbackInfo.value ?: return
        runCatching { com.mobileagent.checkpoint.RunCheckpointStore.markRolledBack(context, id, info.runId) }
        _rollbackInfo.value = null
    }

    fun setMode(mode: ChatMode) {
        val id = activeId ?: return
        // 2026-11-02 计划模式改造：用户手动切走模式时，收起上一轮的"计划已生成"确认条。
        if (mode != ChatMode.PLAN) {
            _planReady.value = null
            runCatching { runCoordinator.clearPlanReady(id) }
        }
        viewModelScope.launch {
            conversations.setMode(id, mode.id)
            refreshMeta()
            notice.value = when (mode) {
                ChatMode.PLAN -> "已切换到计划模式：只做只读探查、先出计划，确认后才执行"
                ChatMode.GOAL -> "已切换到目标模式：先建计划，再自主连续执行到完成"
                ChatMode.DEFAULT -> "已切换到默认模式"
            }
        }
    }

    /**
     * 计划模式：用户点「开始执行」——切回默认模式，按已生成的计划开跑（2026-11-02 计划/目标模式改造）。
     *
     * 确认动作 = 用户点这个按钮（不再依赖模型/提示词）：切模式 + 发一条明确的执行指令。
     */
    fun startPlanExecution() {
        val id = activeId ?: return
        val plan = _planReady.value ?: return
        _planReady.value = null
        runCatching { runCoordinator.clearPlanReady(id) }
        viewModelScope.launch {
            conversations.setMode(id, ChatMode.DEFAULT.id)
            refreshMeta()
            notice.value = "开始执行计划（共 ${plan.steps.size} 步）"
            send(
                "按刚才的计划开始执行（计划共 ${plan.steps.size} 步）。",
                emptyList(), emptyList(), null,
            )
        }
    }

    /** 计划模式：用户点「调整计划」——收起确认条，继续在计划模式里补充/修改计划。 */
    fun dismissPlanConfirm() {
        val id = activeId ?: return
        _planReady.value = null
        runCatching { runCoordinator.clearPlanReady(id) }
    }

    // ---------- 目标模式常驻条上的三个操作：暂停 / 编辑 / 删除（2026-11-02） ----------

    /** 暂停当前目标的执行（停止本轮任务；目标与模式保留，之后可继续）。 */
    fun pauseGoalRun() = stop()

    /** 编辑目标文本（写回该会话的计划文件；没有计划时忽略）。 */
    fun editGoal(text: String) {
        val id = activeId ?: return
        val goal = text.trim()
        if (goal.isEmpty()) return
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                // 编辑目标：先存用户覆盖（条上优先显示这个），有计划时同步改计划 goal，步骤/进度不动。
                runCatching {
                    com.mobileagent.agent.GoalStore.save(
                        context,
                        com.mobileagent.agent.GoalRecord(id, goal, System.currentTimeMillis()),
                    )
                }
                val plan = runCatching { com.mobileagent.agent.PlanStore.load(context, id) }.getOrNull()
                if (plan != null) {
                    runCatching {
                        com.mobileagent.agent.PlanStore.save(
                            context,
                            plan.copy(goal = goal, updatedAt = System.currentTimeMillis()),
                        )
                    }
                }
            }
            if (activeId == id) {
                refreshGoal()
                notice.value = "目标已更新"
            }
        }
    }

    /** 删除目标（清掉目标覆盖与计划文件，并退出目标模式）。 */
    fun deleteGoal() {
        val id = activeId ?: return
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                runCatching { com.mobileagent.agent.GoalStore.clear(context, id) }
                runCatching { com.mobileagent.agent.PlanStore.clear(context, id) }
            }
            _goal.value = null
            _planReady.value = null
            runCatching { runCoordinator.clearPlanReady(id) }
            conversations.setMode(id, ChatMode.DEFAULT.id)
            refreshMeta()
            notice.value = "目标已删除，已退出目标模式"
        }
    }

    fun setWorkspace(path: String?) {
        val id = activeId ?: return
        viewModelScope.launch {
            conversations.setWorkspace(id, path)
            refreshMeta()
            notice.value = if (path.isNullOrBlank()) "已清除工作区" else "工作区已设为 $path"
        }
    }

    fun setApprovalMode(mode: ApprovalMode) {
        viewModelScope.launch {
            settings.setApprovalMode(mode)
            notice.value = "权限模式：${mode.label} —— ${mode.description}"
        }
    }

    /**
     * 2026-11-15 无档位化：执行模式不再由用户选择（[setAgentLevel] 已删除）。
     * 执行深度由客户端按任务内容自动解析（AgentLevels.autoPickMode），UI 只读展示
     * 「自动→逆向/开发」的运行事实；底层 AgentLevel 机制保留，仅移除选择入口。
     */

    /**
     * 话题级模型选择：用户在聊天框换模型只改**当前话题**，不再影响其他话题。
     * 每个话题的模型存在 conversations.modelOverride（providerId::modelId）。
     */
    fun setModel(modelId: String) {
        val id = activeId
        viewModelScope.launch {
            val s = settings.settings.first()
            id?.let {
                conversations.setModelOverride(
                    it,
                    com.mobileagent.data.repo.ConversationModelKey.format(s.providerId, modelId),
                )
            }
            settings.setModel(modelId)
            refreshModelMeta(appSettings.value.copy(model = modelId))
        }
    }

    /**
     * 话题级模型：
     * - 第一次打开、还没有记录的话题 → 把当前全局选择固化成该话题的选择；
     * - 有记录的话题 → 把全局运行配置切到它自己的选择（运行/模型面板都跟着它走）；
     *   其他话题各有自己的记录，不会被带跑。
     */
    private suspend fun applyConversationModel(id: Long) {
        val conv = conversations.getConversation(id) ?: return
        val s = settings.settings.first()
        val saved = com.mobileagent.data.repo.ConversationModelKey.parse(conv.modelOverride)
        if (saved == null) {
            conversations.setModelOverride(
                id,
                com.mobileagent.data.repo.ConversationModelKey.format(s.providerId, s.model),
            )
            return
        }
        if (saved.first == s.providerId && saved.second == s.model) return
        // 2026-11-09 用户反馈：旧话题在"还没配置"时创建，会把它记成话题模型（如没 Key 的 DeepSeek）；
        // 用户后来配好别家，applyConversationModel 又把全局切回那个没配置的旧模型，
        // 结果原话题永远显示"未配置"，必须新建话题。这里只恢复**真正可用**的话题模型；
        // 不可用就把话题模型更新成当前全局配置，不要反向覆盖全局。
        if (!savedConversationModelUsable(saved.first)) {
            conversations.setModelOverride(
                id,
                com.mobileagent.data.repo.ConversationModelKey.format(s.providerId, s.model),
            )
            return
        }
        // 2026-11-04：设置页改的是全局默认；回到已有话题时会切回话题自己的模型。
        // 明确提示一次，避免用户以为"切了 GPT 没生效/被吞了"。
        val switched = runCatching { settings.switchProvider(saved.first, saved.second) }.isSuccess
        if (switched) {
            val name = runCatching { settings.displayName(saved.first, saved.second) }
                .getOrDefault(saved.second)
            notice.value = "本话题仍使用 $name（每个话题独立记住模型；设置页改的是新话题的默认）"
        }
    }

    /** 话题里记住的模型是否真的能跑：地址/模型非空，并且有 Key / OAuth / 允许空 Key。 */
    private suspend fun savedConversationModelUsable(providerId: String): Boolean = runCatching {
        val cfg = settings.configFor(providerId) ?: return@runCatching false
        cfg.baseUrl.isNotBlank() && cfg.model.isNotBlank() &&
            (cfg.oauth || cfg.apiKey.isNotBlank() ||
                com.mobileagent.llm.ProviderRegistry.allowsEmptyKey(providerId))
    }.getOrDefault(false)

    /** 回到聊天页时调用：把当前话题拉回它自己的模型（设置页改全局默认不会污染已有话题）。 */
    fun enforceCurrentConversationModel() {
        viewModelScope.launch { activeId?.let { applyConversationModel(it) } }
    }

    /**
     * 老版本升级上来的话题没有自己的执行模式记录：补一次占位（2026-11-15 无档位化）。
     * 用户侧不再选择档位，所有话题统一记 AUTO；字段保留只为旧数据兼容，不删列。
     */
    private suspend fun ensureConversationLevel(id: Long) {
        val conv = conversations.getConversation(id) ?: return
        if (!conv.agentLevel.isNullOrBlank()) return
        conversations.setAgentLevel(id, AgentLevel.AUTO.id)
        conversations.getConversation(id)?.let { conversation.value = it }
    }

    /**
     * 从模型面板里挑了一个模型：**供应商 + 模型一起切**。
     *
     * 这是用户最想要的用法——配了 DeepSeek 和中转站两家，就直接在输入框这里换，
     * 不用回设置页重填一遍（每家的地址/协议/Key 都各自存着）。
     */
    fun pickProviderModel(providerId: String, modelId: String) {
        viewModelScope.launch {
            val switchedProvider = providerId != appSettings.value.providerId
            runCatching { settings.switchProvider(providerId, modelId) }
                .onFailure { notice.value = "切换失败：${it.message}"; return@launch }
            activeId?.let {
                conversations.setModelOverride(
                    it,
                    com.mobileagent.data.repo.ConversationModelKey.format(providerId, modelId),
                )
            }
            val s = settings.settings.first()
            refreshModelMeta(s)
            val name = runCatching { settings.displayName(providerId, modelId) }.getOrDefault(modelId)
            notice.value = if (switchedProvider) {
                "已切换到 $name（供应商：${providerLabel(providerId)}）"
            } else {
                "已切换模型：$name"
            }
        }
    }

    private fun providerLabel(providerId: String): String =
        providerSummaries.value.firstOrNull { it.providerId == providerId }?.label
            ?: com.mobileagent.llm.ProviderRegistry.byId(providerId).label

    fun setEffort(effort: ReasoningEffort) {
        viewModelScope.launch {
            settings.setReasoningEffort(effort)
            notice.value = "推理强度：${effort.label}" +
                if (effort == ReasoningEffort.DEFAULT) "（不发送该参数）" else ""
        }
    }

    /** 立即压缩上下文（不管当前用量多少，用户主动触发）。 */
    fun manualCompact() {
        val id = activeId ?: return
        if (compaction.value) return
        viewModelScope.launch {
            compaction.value = true
            notice.value = "正在压缩上下文…"
            // 用户主动压缩时用更小的保留窗口，让消息较少时也能生效
            compactor.compact(id, keepTail = 6).fold(
                onSuccess = {
                    notice.value = "已压缩 ${it.summarisedCount} 条历史消息"
                    refreshMeta()
                },
                onFailure = { notice.value = "压缩失败：${it.message}" },
            )
            compaction.value = false
        }
    }

    fun dismissNotice() {
        notice.value = null
    }

    /** 关闭「需要先配置 AI 服务」弹窗（去配置或知道了都算处理过）。 */
    fun dismissConfigRequired() {
        _configRequired.value = false
    }

    /** 关闭「缺权限」弹窗（点了「去开启」/「先跳过」都算处理过）。 */
    fun dismissPermissionRequest() {
        permissionRequest.value = null
        PermissionRequestNotice.consume()
    }

    /** 工作区文件索引（@ 引用补全的数据源）；无工作区为空。 */
    private val _fileIndex = MutableStateFlow<List<String>>(emptyList())
    val fileIndex: StateFlow<List<String>> = _fileIndex

    /** 枚举会话工作区文件（深度 3、最多 400 个，跳过隐藏目录），供 @ 补全过滤。 */
    fun refreshFileIndex() {
        val id = activeId ?: return
        viewModelScope.launch {
            val ws = conversations.getConversation(id)?.workspacePath
            _fileIndex.value = if (ws.isNullOrBlank()) {
                emptyList()
            } else {
                withContext(Dispatchers.IO) {
                    runCatching {
                        val root = File(ws)
                        if (!root.isDirectory) return@runCatching emptyList()
                        // 用 walkSafe 而不是 walkTopDown：后者踩到非法 UTF-8 文件名会 abort 进程
                        com.mobileagent.util.walkSafe(root, maxDepth = 3)
                            .filter { it.isFile }
                            .filter { !it.name.startsWith(".") }
                            .take(400)
                            .map { it.relativeTo(root).path }
                            .toList()
                    }.getOrDefault(emptyList())
                }
            }
        }
    }

    /** 导出当前会话为 Markdown（IO 线程；共享存储不可写时自动降级到 App 目录）。 */
    fun exportConversation() {
        val id = activeId ?: return
        viewModelScope.launch {
            notice.value = "正在导出会话…"
            _exportedFile.value = null
            // 审计 P1：全量 DB 读 + 拼串 + 写盘不能在主线程（长会话会 ANR）
            val exported = withContext(Dispatchers.IO) {
                runCatching {
                val conv = conversations.getConversation(id)
                    ?: throw IllegalStateException("会话不存在")
                val msgs = conversations.listMessages(id)
                val time = java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA)
                val md = buildString {
                    appendLine("# ${conv.title}")
                    appendLine()
                    appendLine(
                        "> 导出时间：${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date())}" +
                            " · 消息 ${msgs.size} 条 · 工作区：${conv.workspacePath ?: "未设置"}",
                    )
                    appendLine()
                    for (m in msgs) {
                        val t = time.format(java.util.Date(m.createdAt))
                        when (m.role) {
                            MessageRole.USER -> {
                                appendLine("## 🧑 用户 · $t")
                                appendLine()
                                appendLine(m.content)
                                appendLine()
                            }

                            MessageRole.ASSISTANT -> {
                                appendLine("## 🤖 助手 · $t")
                                appendLine()
                                if (!m.thinking.isNullOrBlank()) {
                                    appendLine("<details><summary>💭 思考（${m.thinking.length} 字）</summary>")
                                    appendLine()
                                    appendLine(m.thinking)
                                    appendLine()
                                    appendLine("</details>")
                                    appendLine()
                                }
                                appendLine(m.content)
                                appendLine()
                            }

                            MessageRole.TOOL -> {
                                appendLine(
                                    "> 🔧 **${m.toolName ?: "tool"}** → ${if (m.toolOk == false) "失败" else "成功"}" +
                                        "（${m.elapsedMs ?: 0}ms）",
                                )
                                appendLine()
                                appendLine("```")
                                appendLine(m.content.take(2000))
                                appendLine("```")
                                appendLine()
                            }

                            MessageRole.ERROR -> {
                                appendLine("## ⚠️ 错误 · $t")
                                appendLine()
                                // 兜底脱敏：历史行里可能夹着供应商原始异常（含 sk-/Bearer）
                                appendLine(com.mobileagent.util.SensitiveRedactor.redact(m.content).orEmpty())
                                appendLine()
                            }

                            MessageRole.NOTICE -> {
                                appendLine("---")
                                appendLine("*${m.content}*")
                                appendLine()
                            }
                        }
                    }
                }
                // 降级目录：共享 Download → App 外部目录/exports → 内部 files/exports
                val dir = listOfNotNull(
                    java.io.File("/sdcard/Download"),
                    context.getExternalFilesDir(null)?.let { java.io.File(it, "exports") },
                    java.io.File(context.filesDir, "exports"),
                ).firstOrNull { d ->
                    runCatching { if (d.isDirectory || d.mkdirs()) d.canWrite() else false }.getOrDefault(false)
                } ?: throw IllegalStateException("没有可写目录（可在系统设置里给 KAI 授予「所有文件访问」）")
                // 加毫秒，避免同一秒重复导出覆盖上一个文件
                val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss-SSS", java.util.Locale.US).format(java.util.Date())
                val file = java.io.File(dir, exportFileName(conv.title, stamp))
                file.writeText(md)
                file
            }
            }
            exported.fold(
                onSuccess = {
                    // R4-P1 跨会话门控：导出期间切走了，就不要再把旧会话的分享弹窗挂到新会话上；
                    // 但路径仍通过 notice 告知（用户可回原会话再导出/自己找文件）。
                    if (activeId == id) {
                        // Wave2-B 契约：把路径交给 UI 做系统分享（消费后调用 clearExportedFile）
                        _exportedFile.value = it.absolutePath
                        notice.value = "已导出：${it.absolutePath}"
                    } else {
                        notice.value = "已导出（原会话）：${it.absolutePath}"
                    }
                },
                onFailure = { if (activeId == id) notice.value = "导出失败：${it.message}" },
            )
        }
    }

    /** UI 完成系统分享/打开后调用：清空导出路径，避免每次重组都重复弹分享面板。 */
    fun clearExportedFile() {
        _exportedFile.value = null
    }

    /** 分叉会话：把当前对话完整复制为一个新会话（原会话保留）。 */
    fun forkConversation() {
        val id = activeId ?: return
        if (runCoordinator.isCancelling(id)) {
            notice.value = "该话题的任务正在停止，请稍候再分叉"
            return
        }
        viewModelScope.launch {
            runCatching { conversations.forkConversation(id) }
                .onSuccess { newId ->
                    _todos.value = emptyList()
                    _queued.value = emptyList()
                    settings.setActiveConversation(newId)
                    notice.value = "已分叉新会话（原会话保留在列表里）"
                }
                .onFailure { notice.value = "分叉失败：${it.message}" }
        }
    }

    fun refreshMetaNow() {
        viewModelScope.launch { refreshMeta() }
    }

    // ---------- 图片处理 ----------

    /**
     * 从相册 URI 读取并压缩为 base64 JPEG（供多模态消息使用）。
     *
     * 大图（50MP 全尺寸解码 ≈ 192MB）不再整张读进内存：先只读尺寸，再按 2 的幂
     * inSampleSize 采样解码，最后才精确缩放到 maxSide（见 [encodeSampledBase64]）。
     */
    suspend fun loadImage(uri: Uri, maxSide: Int = 1024, quality: Int = 75): String? =
        withContext(Dispatchers.IO) {
            encodeSampledBase64(
                open = { runCatching { context.contentResolver.openInputStream(uri) }.getOrNull() },
                maxSide = maxSide,
                quality = quality,
            )
        }

    /** 文件路径 → 压缩后的 base64 JPEG（「看屏幕」等内部截图用）。 */
    private suspend fun encodeImageFile(path: String, maxSide: Int = 1280, quality: Int = 80): String? =
        withContext(Dispatchers.IO) {
            encodeSampledBase64(
                open = { runCatching { File(path).inputStream() }.getOrNull() },
                maxSide = maxSide,
                quality = quality,
            )
        }

    /**
     * 两段式解码 + EXIF 方向 + 缩放 + JPEG base64（相册大图与内部截图共用）。
     *
     * 顺序固定：① 只读尺寸 → ② 算 inSampleSize（2 的幂，采样后长边仍 ≥ maxSide）
     * → ③ 采样解码 → ④ 应用 EXIF 方向（读失败按 0 度）→ ⑤ 精确缩放到 maxSide 再压缩。
     * 所有 Bitmap 只回收一次：变换/缩放产生新对象时才回收旧对象，最后只回收当前对象。
     *
     * @param open 每次调用返回一个**新的**输入流（尺寸/解码/EXIF 各读一次，读完即关）。
     */
    private fun encodeSampledBase64(open: () -> InputStream?, maxSide: Int, quality: Int): String? =
        runCatching {
            val target = maxSide.coerceAtLeast(1)
            // ① 只读尺寸：inJustDecodeBounds 不分配像素内存（decodeStream 此时按设计返回 null，
            //    所以不能用返回值判失败，只能看 bounds）
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val boundsStream = open() ?: return@runCatching null
            boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
            // ② 采样率：2 的幂，采样后长边仍 ≥ target（最多粗缩到 2 倍以内）
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= target) sample *= 2
            // ③ 采样解码（此时内存占用已降一到两个数量级）
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = open()?.use { BitmapFactory.decodeStream(it, null, options) }
                ?: return@runCatching null
            // ④ EXIF 方向：相册照片竖拍很常见，不应用就会躺倒（读不到按正向）
            val oriented = ExifOrientation.applyTo(decoded, readExifOrientation(open))
            if (oriented !== decoded) decoded.recycle()
            try {
                // ⑤ 精确缩放到 maxSide 内，再压缩成 JPEG base64
                val longSide = maxOf(oriented.width, oriented.height).coerceAtLeast(1)
                val scale = minOf(1f, target.toFloat() / longSide)
                val scaled = if (scale < 1f) {
                    Bitmap.createScaledBitmap(
                        oriented,
                        (oriented.width * scale).toInt().coerceAtLeast(1),
                        (oriented.height * scale).toInt().coerceAtLeast(1),
                        true,
                    )
                } else {
                    oriented
                }
                try {
                    val bos = ByteArrayOutputStream()
                    scaled.compress(Bitmap.CompressFormat.JPEG, quality, bos)
                    Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
                } finally {
                    if (scaled !== oriented) scaled.recycle()
                }
            } finally {
                oriented.recycle()
            }
        }.getOrNull()

    /** 读 EXIF 方向；非 JPEG / 流不可读 / 无标签一律按正向（0 度）处理。 */
    private fun readExifOrientation(open: () -> InputStream?): Int {
        val stream = open() ?: return ExifInterface.ORIENTATION_NORMAL
        return runCatching {
            stream.use {
                ExifInterface(it).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    }

    /**
     * 读取用户选择的文件为附件（不进输入框）：
     * - 原始字节拷贝到应用外部附件目录（Agent 可用 read_file/shell 读取）；
     * - 小文本（≤256KB、无 NUL 字节）内联内容进模型上下文；二进制/超大只存路径。
     * 返回 null 表示读取失败。
     */
    suspend fun loadFileAttachment(uri: Uri, maxInlineBytes: Int = 256 * 1024): FileAttachment? =
        withContext(Dispatchers.IO) {
            runCatching {
                val resolver = context.contentResolver
                val name = resolver.query(uri, null, null, null, null)?.use { cursor ->
                    val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
                } ?: uri.lastPathSegment ?: "file"

                val bytes = resolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: return@runCatching null
                val safeName = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "file" }

                // 拷贝到外部附件目录：路径对 shell 工具（含 root）可读
                val dir = File(context.getExternalFilesDir(null), "attachments").apply { mkdirs() }
                var dest = File(dir, safeName)
                var n = 1
                while (dest.exists()) {
                    val dot = safeName.lastIndexOf('.')
                    dest = if (dot > 0) {
                        File(dir, "${safeName.substring(0, dot)}_$n${safeName.substring(dot)}")
                    } else {
                        File(dir, "${safeName}_$n")
                    }
                    n++
                }
                dest.writeBytes(bytes)

                val isText = bytes.size <= maxInlineBytes && bytes.take(1024).none { it == 0.toByte() }
                val content = if (isText) String(bytes, Charsets.UTF_8).takeIf { it.isNotBlank() } else null
                FileAttachment(
                    name = safeName,
                    path = dest.absolutePath,
                    size = bytes.size.toLong(),
                    content = content,
                    truncated = false,
                )
            }.getOrNull()
        }

    // ---------- 内部 ----------

    private suspend fun refreshModelMeta(s: AppSettings) {
        val display = runCatching { settings.displayName(s.providerId, s.model) }.getOrDefault(s.model)
        modelDisplayName.value = display
        val cache = runCatching { settings.modelCache(s.providerId) }.getOrNull()
        val allModels = cache?.models.orEmpty()
        // 聊天模型面板只显示用户在设置里勾选的模型（空勾选 = 全部）；当前模型永远保留，
        // 避免"取消勾选后当前模型从面板消失"的困惑。
        val selected = runCatching { settings.selectedModelsFor(s.providerId) }.getOrDefault(emptyList())
        val visible = com.mobileagent.data.settings.ProviderProfiles.applySelection(allModels, selected)
        availableModels.value = if (visible.none { it.id == s.model }) {
            val currentInfo = allModels.firstOrNull { it.id == s.model }
            if (currentInfo != null) listOf(currentInfo) + visible else visible
        } else {
            visible
        }
        // 所有已配置供应商的模型：模型面板要能直接跨供应商切换（各个列表已在仓库层按勾选过滤）
        providerSummaries.value = runCatching { settings.providerSummaries() }.getOrDefault(emptyList())
    }

    private fun resolveSkill(text: String): SkillEntity? {
        if (!text.startsWith("/")) return null
        val name = text.removePrefix("/").substringBefore(' ').trim()
        if (name.isEmpty()) return null
        return skillsList.value.firstOrNull { it.enabled && it.name.equals(name, ignoreCase = true) }
    }

    /**
     * 每个会话的滚动锚点（按消息 key + 偏移记录）。
     * 放在 ViewModel 而不是 Composable 的 remember 里：切到「会话列表」时聊天页会被销毁重建，
     * remember 里的锚点会跟着丢，恢复就永远退化成贴底（Bug 2 的滚动位置）。
     */
    private val scrollAnchors = java.util.concurrent.ConcurrentHashMap<Long, ScrollAnchor>()

    /** 界面持续上报「当前会话的首条可见消息」。 */
    fun rememberScrollAnchor(conversationId: Long, anchor: ScrollAnchor) {
        scrollAnchors[conversationId] = anchor
    }

    /**
     * 界面告知「用户此刻是否真的在看这个会话」：
     * 运行层据此决定任务完成时是弹横幅/推通知，还是静默（人就在眼前）。
     *
     * Wave2-B：离开聊天页（conversationId = null）时丢弃尚未消费的语音结果——
     * 回来时 LaunchedEffect 不会再把上一段语音重复追加进输入框（UI 也可以主动调
     * [consumeVoiceFinal] 更早清空）。
     */
    fun markViewing(conversationId: Long?) {
        viewing.set(conversationId)
        if (conversationId == null) discardVoicePending()
    }

    /** 取某会话的滚动锚点；没有则 null（界面退化为贴底显示最新消息）。 */
    fun scrollAnchorFor(conversationId: Long?): ScrollAnchor? = conversationId?.let { scrollAnchors[it] }

    /** 会话被删除时一并清掉锚点。 */
    fun forgetScrollAnchor(conversationId: Long) {
        scrollAnchors.remove(conversationId)
    }

    /**
     * 懒加载某条历史消息的思考链正文（P0-8）：用户第一次展开思考卡时由界面调用。
     *
     * 已加载 / 正在加载时直接返回（反复点展开不会重复查库）；
     * 查询失败也记一笔空内容，避免思考卡永远停在"加载中"。
     */
    fun loadThinking(messageId: Long) {
        if (messageId <= 0L) return
        if (_loadedThinking.value.containsKey(messageId)) return
        if (!thinkingLoading.add(messageId)) return
        viewModelScope.launch {
            val text = runCatching { conversations.thinkingOf(messageId) }.getOrNull()
            thinkingLoading.remove(messageId)
            // map 只在主线程改（viewModelScope 默认 Main），直接替换即可
            _loadedThinking.value = _loadedThinking.value + (messageId to (text ?: ""))
        }
    }

    /** 打开「上下文用量」弹窗前刷新一次，避免消息/估算停在上次切换会话时的旧值。 */
    // 用量去重与速度估算的状态（见 mirrorRunState）
    private var lastUsageKey: String = ""
    private var lastUsageAtMs: Long = 0L

    fun refreshContextUsage() {
        viewModelScope.launch { refreshMeta() }
    }

    /** 当前会话的压缩线（与 AgentLoop 同一公式 [ContextBudget]；界面百分比按它算）。 */
    private fun compactLimitFor(window: Int): Int {
        val level = AgentLevels.resolveForConversation(
            conversation.value?.agentLevel,
            appSettings.value.agentLevel,
        )
        val spec = AgentLevels.spec(level, level)
        return ContextBudget.displayLimitTokens(window, spec.compactRatio)
    }

    /** 把运行中枢里「当前会话」的状态镜像到界面数据源。 */
    private fun mirrorRunState(st: ConversationRunState) {
        if (st.conversationId != activeId) return
        run.value = st.live
        _todos.value = st.todos
        // 目标模式常驻条：计划步数变化时刷新目标/进度（只比步数，避免每条流式事件都读磁盘）。
        if (ui.value.mode == ChatMode.GOAL && _goal.value?.total != st.todos.size) refreshGoal()
        // 计划模式确认条：非空时 UI 显示「计划已生成 · 开始执行」。
        _planReady.value = if (st.planReadySteps.isNotEmpty()) {
            PlanReadyUi(st.planReadyGoal, st.planReadySteps)
        } else {
            null
        }
        _queued.value = st.queued
        _runStartAt.value = st.startAt
        _runningStatus.value = st.status
        // 执行深度的实际解析结果：常驻（自动档要在运行中/结束后都能看出用了哪档）
        _agentLevelRuntime.value = st.agentLevel
        // Wave2-B 契约：停止反馈。用户点停止后按钮/状态行据此进入「正在停止…」
        _cancelling.value = st.cancelling
        // 用户主动停止的标记：界面活动头显示「已停止」而不是「已完成」。
        _lastRunStopped.value = st.lastRunStopped
        if (st.running != mirroredRunning) {
            val finished = !st.running
            mirroredRunning = st.running
            refreshMetaNow()
            if (finished) {
                // 目标模式：跑完刷新一次最终进度（计划步骤状态已落盘）。
                refreshGoal()
                // P0.3：轮末刷新「交付/改动」卡片。收尾先把数据写进内存 store + 事件队列，
                // 这里异步读（内存优先，事件兜底），读到的就是刚结束这一轮的产物。
                refreshTurnArtifacts(st.conversationId)
            } else {
                // 任务开始：上一轮的卡片立刻清空。运行中不展示产物（数据在轮末才定稿）。
                clearTurnArtifacts()
            }
        }
        // 最近一次请求的用量（含缓存命中）由运行层提供，并入上下文用量展示
        if (st.promptTokens != null) {
            // 2026-10-27：补上"速度"和"累计消耗"（用户要求底部指标像桌面端那样成组展示）。
            // 去重：mirrorRunState 会被 StateFlow 反复调用，必须按 (prompt:completion) 组合
            // 判定"这是不是一条新用量"，否则同一份数据会被累加很多次。
            // 注：运行层目前只上报 promptTokens / cachedTokens，没有 completionTokens，
            // 所以"tok/s"暂时算不出来（不编数据）。累计口径 = 每次请求的输入 token 之和，
            // 这正好对应"这个会话一共让模型读了多少字"，也是成本的主要部分。
            contextUsageConversationId = st.conversationId
            val usageKey = st.conversationId.toString() + ":" + (st.promptTokens ?: 0)
            var total: Long = contextUsage.value?.totalTokens ?: 0L
            if (usageKey != lastUsageKey) {
                lastUsageKey = usageKey
                total += (st.promptTokens ?: 0).toLong()
            }
            val windowNow = if (st.contextWindow > 0) st.contextWindow else contextUsage.value?.contextWindow ?: 0
            contextUsage.value = (contextUsage.value ?: ContextUsageState(null, 0, windowNow, 0, false))
                .copy(
                    lastPromptTokens = st.promptTokens,
                    contextWindow = windowNow,
                    cachedTokens = st.cachedTokens,
                    totalTokens = total,
                    compactLimitTokens = compactLimitFor(windowNow),
                    // 运行中的"预计下一次"（TokenMeter 投影，参考值）：任务跑着时先于下一次真实请求变化，
                    // 用户能看到上下文在涨。压缩后运行层会把它置 null（锚点作废），这里跟随清空。
                    projectedTokens = st.projectedTokens,
                )
        }
        // 压缩刚结束：运行层已把过时的「上次请求实际用量」清掉（CompactionDone），
        // 这里立刻按压缩后的历史重算一次，圆环才会马上从 100% 落到压缩后的真实占用。
        if (mirroredCompacting && !st.compacting) {
            viewModelScope.launch { refreshMeta() }
        }
        mirroredCompacting = st.compacting
    }

    /**
     * 刷新当前会话的轮末「交付/改动」卡片（P0.3）。
     *
     * - 读取统一走 [turnArtifacts]（单一读取路径：内存优先、会话事件兜底），界面不自己拼；
     * - 一律异步：事件兜底要读文件，不能卡主线程；
     * - 回调前校验 `activeId`：切会话后迟到的旧结果绝不能画到新会话上
     *   （S11 会话隔离；不用延时/回调顺序承载正确性，用显式身份校验）。
     */
    private fun refreshTurnArtifacts(conversationId: Long?) {
        if (conversationId == null) {
            clearTurnArtifacts()
            return
        }
        viewModelScope.launch {
            val result = runCatching { turnArtifacts.latest(conversationId) }.getOrNull()
            if (activeId == conversationId) _turnArtifacts.value = result
        }
    }

    /** 清空卡片（任务开始 / 切换会话）。单独成函数：一处语义，调用点即接线点。 */
    private fun clearTurnArtifacts() {
        _turnArtifacts.value = null
    }

    private suspend fun refreshMeta() {
        val id = activeId ?: return
        conversation.value = conversations.getConversation(id)
        // 2026-11-05（用户反馈两个 bug）：DB 里的 promptTokens 是**某一次历史请求**的体积。
        // 压缩会把历史换成摘要 + 尾窗（体积显著变小），压缩之前的用量已经过时：
        //  - 继续显示它 → "压缩完还是 100%"；
        //  - 继续拿它判断 → "旧话题 80% 却不压缩"（实际上下文早就不大）。
        // 所以这里用快照：被压缩作废时当作没有实测值，改用实时估算。
        val usage = runCatching { conversations.promptUsageSnapshot(id) }
            .getOrDefault(com.mobileagent.data.repo.PromptUsageSnapshot(null, false))
        val dbTokens = usage.lastPromptTokens
        // 2026-10-27：切会话/新话题后 contextUsageConversationId 已切换，此时必须把 prev 视为空，
        // 否则会把上一个会话的 lastPromptTokens/totalTokens 带进新会话（用户真机截图 bug）。
        val sameConversation = contextUsageConversationId == id
        contextUsageConversationId = id
        val prev = if (sameConversation) contextUsage.value else null
        // 2026-10-27：运行层上报的 promptTokens 比 DB 更及时（DB 要等消息落库）。
        // 之前直接拿 DB 值覆盖，导致刚跑完一轮底部又变回"上下文 0%"、缓存率闪没。
        // 口径：取两者较大值 —— 上下文只会增长，回落只可能是"切了会话/开了新话题"。
        // 2026-11-05：压缩是唯一"合法回落"，此时两者都不能用（都是压缩前的旧值）。
        val lastTokens = when {
            usage.staleAfterCompaction -> null
            prev?.lastPromptTokens == null -> dbTokens
            dbTokens == null -> prev.lastPromptTokens
            else -> maxOf(prev.lastPromptTokens, dbTokens)
        }
        val estimate = runCatching { compactor.estimateTokens(id) }.getOrDefault(0)
        val window = runCatching { settings.effectiveContextWindow() }.getOrDefault(128 * 1024)
        contextUsage.value = ContextUsageState(
            lastPromptTokens = lastTokens,
            estimatedTokens = estimate,
            contextWindow = window,
            // 与持久化消息流取较大值：refreshMeta 可能在消息首次落库前被调用，
            // 单看 DB 会得到 0，导致条数卡死；消息流加载后应立刻以持久化条数为准。
            messageCount = conversations.countMessages(id).coerceAtLeast(
                if (persisted.value.conversationId == id) persisted.value.messages.size else 0,
            ),
            hasSummary = !conversations.getConversation(id)?.summary.isNullOrBlank(),
            // 刷新会话元数据时保留最近一次请求的缓存命中与累计消耗（避免闪没）
            cachedTokens = prev?.cachedTokens,
            totalTokens = prev?.totalTokens ?: 0L,
            compactLimitTokens = compactLimitFor(window),
            // 运行中刷新元数据（例如打开"上下文用量"弹窗会先 refreshContextUsage）时，
            // 必须保留运行层实时投影：它是 TokenMeter 的"预计下一次"，只存在于运行态，
            // DB/估算里都没有。丢了它，弹窗就会出现"有上次实测、却没有预计下一次"的断档。
            // 任务结束后（mirroredRunning=false）不保留：改用压缩后的最新估算，避免旧锚点残留
            // （与 promptTokens 压缩作废同一纪律）。
            projectedTokens = if (mirroredRunning && sameConversation) prev?.projectedTokens else null,
        )
        // 目标模式常驻条：会话切换/元数据刷新时也刷新一次"当前目标"。
        refreshGoal()
    }

    /**
     * 持久消息段 + 实时段的组合入口。
     *
     * 关键性能点（P0-8 收尾）：运行中 `run` 每来一个 token 都会触发 combine，
     * 但**已落库消息段**只依赖 (会话, 消息行, 运行态, 冻结前缀, 已加载思考)，与流式文本无关，
     * 所以对它做引用级缓存：命中时直接复用上次的 DisplayItem 列表，
     * 流式期间每 token 不再对几百条历史重跑 TurnStats / 交付文件 / 可见裁剪 / ToolCard 重建。
     */
    private fun buildItems(
        conversationId: Long?,
        rows: List<MessageRow>,
        r: LiveRunState?,
        running: Boolean,
        loadedThinking: Map<Long, String>,
    ): List<DisplayItem> {
        val persisted = persistedItemsCached(conversationId, rows, running, r?.startCount, loadedThinking)
        val liveItems = buildLiveItems(r, running)
        // 没有实时步骤时直接把缓存列表原样交出去（引用相等，列表比较/重组都可快速短路）
        return if (liveItems.isEmpty()) persisted else persisted + liveItems
    }

    /**
     * 持久段缓存 key。
     *
     * rows / loadedThinking 用**引用**（===）比较：Room 每次 emit 都是新的 List 实例，
     * 深比较长列表本身就会把性能吃回去，所以命中判断在 [persistedItemsCached] 里手工做引用相等，
     * 不用这个 data class 的 equals。
     */
    private data class PersistedCacheKey(
        val conversationId: Long?,
        val rowsRef: List<MessageRow>,
        val running: Boolean,
        val startCount: Int,
        val loadedThinkingRef: Map<Long, String>,
    )

    private var persistedCacheKey: PersistedCacheKey? = null
    private var persistedCacheValue: List<DisplayItem> = emptyList()

    /**
     * 带引用级缓存的持久消息段。
     *
     * 失效来源全部由 key 自然覆盖（不做手动 clear，避免漏清）：
     * - 消息落库/删除/编辑回滚 → Room 发新 List（rowsRef 变）；
     * - 思考卡懒加载完成 → _loadedThinking 换新 map（loadedThinkingRef 变）；
     * - 任务起跑/收尾 → running 变；新一轮开始 → startCount 变；
     * - 切会话 → conversationId 变（门控失败时为 null），不会把上一会话的列表复用到新会话。
     */
    private fun persistedItemsCached(
        conversationId: Long?,
        rows: List<MessageRow>,
        running: Boolean,
        startCount: Int?,
        loadedThinking: Map<Long, String>,
    ): List<DisplayItem> {
        // startCount 为 null 与 <=0 在 frozenPrefixCount 里语义相同（都是"全部可见"），归一成 -1 便于比较
        val frozen = startCount ?: -1
        val cached = persistedCacheKey
        if (cached != null &&
            cached.conversationId == conversationId &&
            cached.running == running &&
            cached.startCount == frozen &&
            cached.rowsRef === rows &&
            cached.loadedThinkingRef === loadedThinking
        ) {
            return persistedCacheValue
        }
        val value = buildPersistedItems(rows, running, frozen, loadedThinking)
        persistedCacheKey = PersistedCacheKey(conversationId, rows, running, frozen, loadedThinking)
        persistedCacheValue = value
        return value
    }

    /**
     * 持久消息段（历史）：可见裁剪 → TurnStats → 交付文件 → DisplayItem 列表。
     *
     * @param loadedThinking 历史消息懒加载出来的思考正文（messageId → thinking）；未加载的不在 map 里。
     */
    private fun buildPersistedItems(
        msgs: List<MessageRow>,
        running: Boolean,
        startCount: Int?,
        loadedThinking: Map<Long, String>,
    ): List<DisplayItem> {
        val items = ArrayList<DisplayItem>()
        // 冻结前缀：startCount 非法（<=0，说明实时状态与消息列表不同步）时退化为"全部可见"，
        // 绝不出现 take(0) 把整段历史吃掉的"上下文丢失"（Bug 2）
        val visible = visibleDuringRunRows(msgs, startCount)
        // 「这条回答花了多少」：按轮汇总用量（token/缓存/花费/耗时），挂到每轮最后一条回复下。
        // 只从 visible 里算：运行中本轮的消息还没进可见列表（走实时步骤渲染），
        // 所以不会出现"跑一半先显示个半截数字"的闪烁。
        val turnStats = TurnStats.indexRows(visible)
        // 交付文件（用户反馈：打包完成后，回复结尾应该像 Codex 一样直接给文件卡片）：
        // 把最后一条回复里**提到的文件**解析成本轮工具实际产生的真实路径。
        // 只在任务不在跑时算（运行中不打扰、也可省掉流式期间的重复扫描）；
        // 解析不出来就不给卡片——绝不猜路径。
        val deliverablesByMsg = if (!running) collectDeliverables(visible) else emptyMap()
        // 只有"最后一条错误"才显示继续/重来按钮，避免历史错误上出现误导入口
        val lastErrorId = visible.lastOrNull { it.role == MessageRole.ERROR }?.id
        var i = 0
        while (i < visible.size) {
            val m = visible[i]
            when (m.role) {
                MessageRole.USER -> items.add(
                    DisplayItem.UserMsg(
                        "u${m.id}",
                        m.id,
                        m.content,
                        conversations.parseImages(m),
                        conversations.parseFiles(m),
                        createdAt = m.createdAt,
                    ),
                )

                MessageRole.ASSISTANT -> {
                    val calls = conversations.parseToolCalls(m)
                    // Wave2-B 契约：工具截图落库形态是「assistant + 空正文 + attachmentsJson 路径」，
                    // 这里把路径映射成 evidenceImages 交给 UI 渲染缩略图/全屏查看。
                    val ownEvidence = conversations.parseImagePaths(m)
                    // 纯证据行（截图）：caption 历史上塞在 thinking 列里，不能当"已深度思考"展示，
                    // 否则聊天里会出现一张莫名其妙的思考卡（截图本身才是证据，由 UI 渲染）。
                    val evidenceOnly = isEvidenceOnlyAssistantRow(m.content, calls.isNotEmpty(), ownEvidence)
                    // R4-P1：把夹在本轮里的截图证据行跳过并合并进本轮，再收集工具结果行。
                    // 旧实现遇到截图行就 break → A 没有工具卡；随后截图行会把后面的 TOOL 全吞掉，
                    // 而且拿不到 calls → args 为空（用户看不到当时跑了什么命令）。
                    val plan = planAssistantTurn(
                        startIndex = i,
                        rows = visible,
                        calls = calls,
                        toolCallsOf = { conversations.parseToolCalls(it) },
                        imagePathsOf = { conversations.parseImagePaths(it) },
                    )
                    val cards = plan.toolRows.map { t ->
                        val call = calls.firstOrNull { it.id == t.toolCallId }
                        ToolCard(
                            key = "t${t.id}",
                            name = t.toolName ?: "tool",
                            args = call?.arguments ?: "",
                            status = if (t.toolOk == false) ToolStatus.FAILED else ToolStatus.OK,
                            output = t.content,
                            elapsedMs = t.elapsedMs,
                        )
                    }
                    items.add(
                        DisplayItem.AssistantMsg(
                            key = "a${m.id}",
                            messageId = m.id,
                            text = m.content,
                            tools = cards,
                            // 历史消息不整行带 thinking：只给长度摘要，正文等用户点开再懒加载
                            thinking = if (evidenceOnly) null else loadedThinking[m.id],
                            thinkingLength = if (evidenceOnly) 0 else m.thinkingLength,
                            stats = turnStats[m.id],
                            deliverables = deliverablesByMsg[m.id] ?: emptyList(),
                            evidenceImages = ownEvidence + plan.evidenceImages,
                        ),
                    )
                    i = plan.endIndex
                    continue
                }

                MessageRole.ERROR -> {
                    val prev = items.lastOrNull()
                    items.add(
                        DisplayItem.ErrorMsg(
                            "e${m.id}",
                            // Wave2-B：原始错误（尤其供应商的英文 4xx/5xx）在展示层本地化成
                            // 中文可操作提示；DB 仍保留原文，方便诊断/导出。
                            errorTextForDisplay(m.content),
                            canContinue = m.id == lastErrorId && canContinueFrom(prev),
                            raw = m.content,
                        ),
                    )
                }

                MessageRole.NOTICE -> items.add(DisplayItem.NoticeMsg("n${m.id}", m.content))

                else -> Unit
            }
            i++
        }
        return items
    }

    /** 实时段：只渲染本轮尚未落库的步骤（流式正文/思考/工具卡），每 token 重算的只有这一小段。 */
    private fun buildLiveItems(r: LiveRunState?, running: Boolean): List<DisplayItem> {
        if (r == null) return emptyList()
        val items = ArrayList<DisplayItem>(r.steps.size)
        r.steps.forEach { step ->
            val empty = step.text.isEmpty() && step.tools.isEmpty() && step.thinking.isEmpty()
            // 空步骤在**运行中**也要显示：模型在思考 / 等上游返回时，页面上必须有东西在动。
            // 真机反馈：等 100 多秒时消息区一片空白，只有输入框上方一行小字，看着像卡死了。
            // 运行结束后（running=false）就过滤掉，避免留一个空气泡。
            if (!empty || running) {
                items.add(
                    DisplayItem.AssistantMsg(
                        key = "live-${step.step}",
                        text = step.text,
                        tools = step.tools,
                        live = true,
                        thinking = step.thinking.takeIf { it.isNotEmpty() },
                    ),
                )
            }
        }
        return items
    }

    /**
     * 交付文件解析：最后一条回复里提到的文件 → 真实路径（供回复下方文件卡片）。
     *
     * 索引来源 = 本轮（最后一条用户消息之后）所有**工具消息内容**与**助手消息的工具参数**里
     * 出现的绝对路径 —— 于是「打包完成：WallOfInsanity.zip」这种只写文件名的回复，
     * 也能对回 /sdcard/Download/WallOfInsanity.zip 这种真实产物。
     */
    private fun collectDeliverables(msgs: List<MessageRow>): Map<Long, List<String>> {
        val k = msgs.indexOfLast { it.role == MessageRole.ASSISTANT && it.content.isNotBlank() }
        if (k < 0) return emptyMap()
        val u = msgs.subList(0, k).indexOfLast { it.role == MessageRole.USER }
        val from = if (u < 0) 0 else u + 1
        if (k - from <= 0) return emptyMap() // 回复紧跟在用户消息后（没有工具步骤）→ 没有可交付的东西
        val known = LinkedHashSet<String>()
        for (i in from until k) {
            val m = msgs[i]
            when (m.role) {
                MessageRole.ASSISTANT -> {
                    known.addAll(FileLinks.extract(m.content))
                    conversations.parseToolCalls(m).forEach { call ->
                        known.addAll(FileLinks.extract(call.arguments))
                    }
                }
                MessageRole.TOOL -> known.addAll(FileLinks.extract(m.content))
                else -> Unit
            }
        }
        if (known.isEmpty()) return emptyMap()
        val resolved = FileLinks.resolveMentions(msgs[k].content, known)
        return if (resolved.isEmpty()) emptyMap() else mapOf(msgs[k].id to resolved)
    }

    override fun onCleared() {
        // 只是"没人在看这个会话"了：任务跑在应用级 RunCoordinator 里，不受影响
        viewing.set(null)
        voiceController.stop()
        super.onCleared()
    }
}

// ---------------------------------------------------------------------------
// Wave2-B 纯逻辑（无 Android 依赖，可 JVM 单测）
// ---------------------------------------------------------------------------

/** 语音待消费结果的存活时间：UI 一直不消费时自动清掉，避免回到聊天页重复注入。 */
private const val VOICE_PENDING_TTL_MS = 60_000L

/** 同一会话同一内容在这个窗口内重复提交视为误触（双击发送）。 */
internal const val DUPLICATE_SEND_WINDOW_MS = 1_000L

/**
 * 会先 stopAndJoin / 改消息的互斥动作（重试、继续、编辑重发）：
 * 同一会话同一时间只允许一个在飞，防止双击双发/双重回退。
 */
internal class ConversationActionGate {
    private val busy = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    /** @return true = 抢到执行权（调用方必须在 finally 里 [finish]）；false = 已有动作在飞。 */
    fun tryBegin(conversationId: Long): Boolean = busy.add(conversationId)

    fun finish(conversationId: Long) {
        busy.remove(conversationId)
    }

    fun isBusy(conversationId: Long): Boolean = conversationId in busy
}

/** 连点发送去重：同一会话同一内容在 [windowMs] 内只接受一次。 */
internal class DuplicateSendGuard(private val windowMs: Long = DUPLICATE_SEND_WINDOW_MS) {
    private var lastKey: String? = null
    private var lastAt: Long = 0L

    @Synchronized
    fun shouldAccept(key: String, now: Long): Boolean {
        val elapsed = now - lastAt
        val duplicate = key == lastKey && elapsed in 0..windowMs
        if (!duplicate) {
            lastKey = key
            lastAt = now
        }
        return !duplicate
    }

    /**
     * 清空去重状态：删除/编辑/回退消息后调用。
     * 否则"删掉刚发的消息→改一下→重新发送"可能被 1 秒窗口误判成双击。
     */
    @Synchronized
    fun reset() {
        lastKey = null
        lastAt = 0L
    }
}

/**
 * 发送指纹：会话 + 文本 + 附件特征。
 * 图片用「数量 + 每张长度 + 内容 hashCode」：长度+前 24 字符会被 JPEG base64 的公共前缀骗过。
 */
internal fun sendFingerprint(
    conversationId: Long,
    text: String,
    imagesBase64: List<String>,
    files: List<FileAttachment>,
): String = buildString {
    append(conversationId).append('|').append(text)
    append('|').append(imagesBase64.size)
    imagesBase64.forEach { append(':').append(it.length).append('#').append(it.hashCode()) }
    append('|').append(files.size).append(':').append(files.joinToString(",") { it.path ?: it.name })
}

/**
 * 「继续生成」时带进续写请求的失败原因（纯函数，可单测）：
 * 结构化失败总结只取「卡点」一行并去 Markdown 标记；普通错误走展示层本地化；
 * 已脱敏占位不会被再次改写。绝不把整段结构化总结塞进用户气泡。
 */
internal fun continuationReason(raw: String?): String? {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return null
    val point = text.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.startsWith("卡点") || it.startsWith("- 卡点") }
        ?.removePrefix("- ")
        ?.let { if (it.startsWith("卡点：")) it.removePrefix("卡点：").trim() else it }
    val picked = point ?: errorTextForDisplay(text).lineSequence().firstOrNull().orEmpty()
    // 兜底脱敏：卡点行里可能夹着供应商原始异常（含 sk-/Bearer）
    return com.mobileagent.agent.FailureText
        .redact(picked)
        .takeIf { it.isNotBlank() }
        ?.take(200)
}

/** 语音结果投递判定：只投递比已消费 seq 更新的非空文本。 */
internal object VoicePending {
    fun shouldDeliver(incoming: Pair<Int, String>?, consumedSeq: Int): Boolean {
        if (incoming == null) return false
        if (incoming.second.isBlank()) return false
        return incoming.first > consumedSeq
    }

    /** 同一段文本在 [windowMs] 内重复投递（Vosk onResult/onFinalResult 双回调）→ 只追加一次。 */
    fun isRepeatedText(
        text: String,
        lastText: String?,
        lastAt: Long,
        now: Long,
        windowMs: Long = 3_000L,
    ): Boolean {
        if (lastText == null || lastText != text) return false
        val elapsed = now - lastAt
        return elapsed in 0..windowMs
    }
}

/**
 * 判断一条 assistant 消息是不是「纯截图证据行」：
 * 没有正文、没有工具调用、只有附件路径（`ConversationRepository.addImageMessage` 的产物）。
 * 这种行的 thinking/caption 不应该当成思考链展示。
 */
internal fun isEvidenceOnlyAssistantRow(
    content: String,
    hasToolCalls: Boolean,
    evidenceImages: List<String>,
): Boolean = content.isBlank() && !hasToolCalls && evidenceImages.isNotEmpty()

/**
 * 一次 assistant 回合的展示计划（纯函数，可单测）：
 * 跳过夹在中间、本属于这一轮的「纯截图证据行」，把它们的图片路径合并进本轮，
 * 同时继续收集工具结果行 —— 避免旧实现里"A 没有工具卡 / 截图气泡吞掉 TOOL / 工具卡参数为空"。
 *
 * @param startIndex assistant 行下标（函数从 startIndex+1 开始扫描）
 * @param calls 本轮 assistant 声明的 tool calls（空 = 旧式孤儿工具结果仍归属本轮）
 */
internal data class AssistantTurnPlan(
    val toolRows: List<MessageRow>,
    val evidenceImages: List<String>,
    val endIndex: Int,
)

internal fun planAssistantTurn(
    startIndex: Int,
    rows: List<MessageRow>,
    calls: List<com.mobileagent.llm.LlmToolCall>,
    toolCallsOf: (MessageRow) -> List<com.mobileagent.llm.LlmToolCall>,
    imagePathsOf: (MessageRow) -> List<String>,
): AssistantTurnPlan {
    val toolRows = ArrayList<MessageRow>()
    val evidence = LinkedHashSet<String>()
    var j = startIndex + 1
    while (j < rows.size) {
        val row = rows[j]
        when {
            row.role == MessageRole.TOOL -> {
                val belongs = calls.isEmpty() || calls.any { it.id == row.toolCallId }
                if (!belongs) break
                toolRows.add(row)
                j++
            }

            row.role == MessageRole.ASSISTANT &&
                isEvidenceOnlyAssistantRow(row.content, toolCallsOf(row).isNotEmpty(), imagePathsOf(row)) -> {
                // 截图证据行：属于上一轮的工具证据 → 合并图片，不单独产出气泡
                evidence.addAll(imagePathsOf(row))
                j++
            }

            else -> break
        }
    }
    return AssistantTurnPlan(toolRows = toolRows, evidenceImages = evidence.toList(), endIndex = j)
}

/** 导出文件名（纯函数）：标题里的路径非法字符替换掉，长度截断，时间戳由调用方给。 */
internal fun exportFileName(title: String, stamp: String): String {
    val safe = title.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(20).ifBlank { "会话" }
    return "KAI-$safe-$stamp.md"
}

/**
 * 错误消息的展示文本（纯函数）：先本地化，再把结构化总结的 Markdown 标记去掉。
 *
 * 为什么：Wave2-A 的失败总结是 `## 本轮未完成` + `- 进度/已完成/卡点/下一步` 的 Markdown，
 * 而当前 ErrorBlock 是纯 Text 渲染（不是 MarkdownText），用户会看到 "##"/"- " 原始符号。
 * 这里只做展示层归一，DB 里仍存原文。
 */
internal fun errorTextForDisplay(raw: String?): String {
    val localized = com.mobileagent.agent.FailureText.localize(raw)
    return localized.lineSequence()
        .joinToString("\n") { line ->
            when {
                line.startsWith("### ") -> line.removePrefix("### ")
                line.startsWith("## ") -> line.removePrefix("## ")
                line.startsWith("- ") -> line.removePrefix("- ")
                else -> line
            }.trimEnd()
        }
        .trim()
}
