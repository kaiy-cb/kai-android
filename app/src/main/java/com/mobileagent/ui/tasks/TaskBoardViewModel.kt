package com.mobileagent.ui.tasks

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mobileagent.agent.RunCoordinator
import com.mobileagent.agent.RunRegistry
import com.mobileagent.agent.ToolStatus
import com.mobileagent.data.repo.ConversationRepository
import com.mobileagent.data.settings.SettingsRepository
import com.mobileagent.tools.ApprovalGate
import com.mobileagent.tools.QuestionGate
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 任务看板（对标桌面 Agent 的「多任务可见性」）：
 * 手机上的任务经常跑在其它页面/其它会话里，用户切走后看不到进度，
 * 只能靠通知猜。这里把**所有正在运行的会话**汇总成一屏：
 * 状态、耗时、排队数、待审批/待回答、上下文占用、清单进度、最近动作，
 * 并支持直接打开会话或停止任务。
 *
 * 数据全部来自现有应用级状态（RunRegistry / RunCoordinator / 两个闸门），
 * 不新增存储、不改变执行链——看板只是只读视图（停止除外）。
 */
@HiltViewModel
class TaskBoardViewModel @Inject constructor(
    private val conversations: ConversationRepository,
    private val runRegistry: RunRegistry,
    private val runCoordinator: RunCoordinator,
    private val approvalGate: ApprovalGate,
    private val questionGate: QuestionGate,
    private val settings: SettingsRepository,
    /** 任务自动化：定时任务 / 通知触发的列表与取消（原先只有文件、没有界面）。 */
    private val automationStore: com.mobileagent.automation.AutomationStore,
    private val scheduleManager: com.mobileagent.service.ScheduleManager,
) : ViewModel() {

    data class TaskRow(
        val id: Long,
        val title: String,
        val status: String,
        val startAt: Long,
        val queued: Int,
        val pendingApproval: String?,
        val pendingQuestion: String?,
        val promptTokens: Int?,
        val contextWindow: Int,
        val steps: Int,
        val latestAction: String?,
        val todosDone: Int,
        val todosTotal: Int,
        val cancelling: Boolean,
    )

    private val _rows = MutableStateFlow<List<TaskRow>>(emptyList())
    val rows: StateFlow<List<TaskRow>> = _rows

    /** 最近结束的任务（内存态，不落存储）：失败的可一键重试。 */
    data class RecentRow(
        val id: Long,
        val title: String,
        val error: String?,
        val startedAt: Long,
        val endedAt: Long,
        val steps: Int,
    )

    /** 任务详情弹窗数据（步骤来自 RunCoordinator 的实时快照，不新增存储）。 */
    data class DetailStep(
        val step: Int,
        val tools: List<String>,
        val text: String,
    )

    data class TaskDetail(
        val id: Long,
        val title: String,
        val status: String,
        val error: String?,
        val startedAt: Long,
        val steps: List<DetailStep>,
        val queued: Int,
        val pendingApproval: String?,
        val pendingQuestion: String?,
    )

    private val _recent = MutableStateFlow<List<RecentRow>>(emptyList())
    val recent: StateFlow<List<RecentRow>> = _recent

    private val _detail = MutableStateFlow<TaskDetail?>(null)
    val detail: StateFlow<TaskDetail?> = _detail

    private var prevRunningIds: Set<Long> = emptySet()

    private val _automation = MutableStateFlow(com.mobileagent.automation.AutomationStore.Snapshot())
    val automation: StateFlow<com.mobileagent.automation.AutomationStore.Snapshot> = _automation

    /** 新建定时任务的错误提示（null = 没有错误）。 */
    private val _scheduleError = MutableStateFlow<String?>(null)
    val scheduleError: StateFlow<String?> = _scheduleError

    /** 最近一次成功新建的时间戳（界面据此关闭对话框；0 = 还没成功过）。 */
    private val _scheduleAdded = MutableStateFlow(0L)
    val scheduleAdded: StateFlow<Long> = _scheduleAdded

    private var titles: Map<Long, String> = emptyMap()

    init {
        // 标题跟随会话列表更新（重命名后看板也要变）
        viewModelScope.launch {
            conversations.conversations().collect { list ->
                titles = list.associate { it.id to it.title }
                refresh()
            }
        }
        // 每秒刷新一次：耗时、状态文字、最近动作、清单进度都会动
        viewModelScope.launch {
            while (isActive) {
                refresh()
                delay(1_000)
            }
        }
        // 定时/触发规则变化不频繁：3 秒一轮够用，也避免文件 IO 太勤
        viewModelScope.launch {
            while (isActive) {
                refreshAutomation()
                delay(3_000)
            }
        }
    }

    fun refresh() {
        val running = runRegistry.running.value
        val approvals = approvalGate.pendingByConversation.value
        val questions = questionGate.pendingByConversation.value
        val prevRows = _rows.value.associateBy { it.id }
        val endedIds = prevRunningIds - running
        if (endedIds.isNotEmpty()) {
            val now = System.currentTimeMillis()
            val ended = endedIds.mapNotNull { id ->
                val row = prevRows[id] ?: return@mapNotNull null
                val runState = runCatching { runCoordinator.state(id).value }.getOrNull()
                RecentRow(
                    id = id,
                    title = row.title,
                    error = runState?.lastRunError,
                    startedAt = row.startAt,
                    endedAt = now,
                    steps = row.steps,
                )
            }
            if (ended.isNotEmpty()) {
                _recent.value = (ended + _recent.value)
                    .distinctBy { it.id }
                    .take(10)
            }
        } else {
            // 正在跑的任务从"最近结束"里移除，避免同一任务重复出现
            val runningNow = running
            _recent.value = _recent.value.filterNot { it.id in runningNow }
        }
        prevRunningIds = running
        _rows.value = running.sortedBy { it }.mapNotNull { id ->
            val state = runCatching { runCoordinator.state(id).value }.getOrNull() ?: return@mapNotNull null
            val live = state.live
            val latest = live?.steps?.lastOrNull()?.tools?.lastOrNull()
            TaskRow(
                id = id,
                title = titles[id] ?: ("会话 #" + id),
                status = state.status,
                startAt = state.startAt,
                queued = state.queued.size,
                pendingApproval = approvals[id]?.let { it.toolName + " · " + it.summary },
                pendingQuestion = questions[id]?.question,
                promptTokens = state.promptTokens,
                contextWindow = state.contextWindow,
                steps = live?.steps?.size ?: 0,
                latestAction = latest?.let { tool ->
                    val tail = when (tool.status) {
                        ToolStatus.RUNNING -> "执行中"
                        ToolStatus.OK -> "已完成"
                        ToolStatus.FAILED -> "失败"
                    }
                    tool.name + "（" + tail + "）"
                },
                todosDone = state.todos.count { it.isDone },
                todosTotal = state.todos.size,
                cancelling = state.cancelling,
            )
        }
    }

    /** 打开任务详情弹窗（步骤/耗时/状态/最近动作）。 */
    fun showDetail(id: Long) {
        val row = _rows.value.firstOrNull { it.id == id }
        val state = runCatching { runCoordinator.state(id).value }.getOrNull()
        val live = state?.live
        _detail.value = TaskDetail(
            id = id,
            title = row?.title ?: titles[id] ?: ("会话 #" + id),
            status = if (row?.cancelling == true) "正在停止…" else (state?.status ?: "运行中"),
            error = state?.lastRunError,
            startedAt = state?.startAt?.takeIf { it > 0L } ?: (row?.startAt ?: 0L),
            steps = live?.steps?.map { step ->
                DetailStep(
                    step = step.step,
                    tools = step.tools.map { tool ->
                        tool.name + when (tool.status) {
                            ToolStatus.RUNNING -> "（执行中）"
                            ToolStatus.OK -> "（完成）"
                            ToolStatus.FAILED -> "（失败）"
                        }
                    },
                    text = step.text.trim().take(200),
                )
            }.orEmpty(),
            queued = row?.queued ?: 0,
            pendingApproval = row?.pendingApproval,
            pendingQuestion = row?.pendingQuestion,
        )
    }

    fun dismissDetail() {
        _detail.value = null
    }

    /** 失败重试：走现有的 RunCoordinator（删最后一条用户消息并原样重发）。 */
    fun retry(id: Long) {
        viewModelScope.launch {
            val ok = runCatching { runCoordinator.retryLast(id) }.getOrDefault(false)
            if (ok) {
                _recent.value = _recent.value.filterNot { it.id == id }
                refresh()
            }
        }
    }

    /** 打开会话：先切换当前会话，再由界面导航到聊天页。 */
    fun open(id: Long) {
        viewModelScope.launch {
            runCatching { settings.setActiveConversation(id) }
            runRegistry.clearUnseen(id)
        }
    }

    /** 停止某个会话的任务（幂等：不在跑时无副作用）。 */
    fun stop(id: Long) {
        // F1-6 ANR 修复（2026-11-04）：runCoordinator.stop() 会同步取 SessionTaskController
        // 的锁，任务收尾/队列写入可能正持有该锁；在看板点"停止"时在主线程同步调用会把 UI 卡住。
        // 与 ChatViewModel.stop 保持一致：丢到 IO 线程，点击立即返回。
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { runCoordinator.stop(id) }
        }
    }

    // ---------- 任务自动化（定时任务 / 通知触发） ----------

    fun refreshAutomation() {
        viewModelScope.launch { _automation.value = automationStore.load() }
    }

    fun cancelSchedule(raw: String) {
        viewModelScope.launch {
            runCatching { automationStore.cancelSchedule(raw) }
            refreshAutomation()
        }
    }

    fun deleteTrigger(raw: String) {
        viewModelScope.launch {
            runCatching { automationStore.deleteTrigger(raw) }
            refreshAutomation()
        }
    }

    fun clearScheduleError() {
        _scheduleError.value = null
    }

    /**
     * 新建定时任务：时间文本 `yyyy-MM-dd HH:mm`，投递到当前会话。
     * 成功后立即重排闹钟；失败把原因放到 [scheduleError] 给界面展示。
     */
    fun addSchedule(timeText: String, instruction: String) {
        val trimmed = instruction.trim()
        if (trimmed.isEmpty()) {
            _scheduleError.value = "指令不能为空"
            return
        }
        val atMillis = runCatching {
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
                .apply { isLenient = false }
                .parse(timeText.trim())
                ?.time
        }.getOrNull()
        if (atMillis == null) {
            _scheduleError.value = "时间格式要写成 yyyy-MM-dd HH:mm，例如 2026-10-24 09:00"
            return
        }
        if (atMillis <= System.currentTimeMillis()) {
            _scheduleError.value = "这个时间已经过去了，请填一个未来的时间"
            return
        }
        viewModelScope.launch {
            val conversationId = settings.activeConversationId.first() ?: 0L
            if (conversationId <= 0L) {
                _scheduleError.value = "还没有可投递的会话：先打开任意会话再新建"
                return@launch
            }
            runCatching { scheduleManager.append(atMillis, conversationId, trimmed) }
                .onFailure {
                    _scheduleError.value = "保存失败：" + (it.message ?: "未知错误")
                    return@launch
                }
            runCatching { scheduleManager.reschedule() }
            _scheduleError.value = null
            _scheduleAdded.value = System.currentTimeMillis()
            refreshAutomation()
        }
    }
}
