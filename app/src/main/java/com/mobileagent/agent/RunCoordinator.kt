package com.mobileagent.agent

import android.content.Context
import com.mobileagent.agent.artifacts.TurnArtifactsCodec
import com.mobileagent.agent.workspace.WorkspaceChangeTracker
import com.mobileagent.agent.workspace.WorkspaceChanges
import com.mobileagent.data.db.MessageRole
import com.mobileagent.data.repo.ConversationRepository
import com.mobileagent.data.repo.FileAttachment
import com.mobileagent.data.db.SkillEntity
import com.mobileagent.data.repo.SkillRepository
import com.mobileagent.data.sessionlog.SessionEventRecorder
import com.mobileagent.data.settings.SettingsRepository
import com.mobileagent.service.AgentForegroundService
import com.mobileagent.tools.ApprovalGate
import com.mobileagent.tools.DeliverablesStore
import com.mobileagent.tools.QuestionGate
import com.mobileagent.util.CompletionSignal
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * 多话题并行的运行中枢（Supervisor 模式，对齐 Claude Code 的 Agent View）：
 *
 * - **应用级作用域**：任务跑在自己的 SupervisorJob 里，生命周期与任何界面页面解耦——
 *   切对话、进设置、进会话列表、锁屏都不打断；界面只是这些 StateFlow 的消费者。
 * - **会话级隔离**：每个会话一份 [ConversationRunState]（实时步骤 / 清单 / 队列 / 计时），
 *   互不干扰，切走再切回看到的是它自己的完整状态。
 * - **完成广播**：任务结束时发 [RunCompletion]，由界面层决定弹横幅还是推系统通知。
 *
 * 界面层（ChatViewModel）只负责：把用户动作转发进来、把当前会话的状态镜像给自己的 UI。
 */
@Singleton
class RunCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val conversations: ConversationRepository,
    private val settings: SettingsRepository,
    private val agentLoop: AgentLoop,
    private val skills: SkillRepository,
    private val approvalGate: ApprovalGate,
    private val questionGate: QuestionGate,
    private val runRegistry: RunRegistry,
    private val viewing: ViewingState,
    private val guidance: GuidanceQueue,
    /** 定时任务（P2-11）：任务收尾时重排闹钟，让刚写进 schedules.txt 的任务即刻生效。 */
    private val scheduleManager: com.mobileagent.service.ScheduleManager,
    /** 工作区变更追踪（DSH workspace-changes 移植）：轮开始记 git 基线、轮结束出摘要。 */
    private val workspaceChanges: WorkspaceChangeTracker,
    /** 会话事件日志（旁路）：记录本轮 workspace_changes / presented_files。 */
    private val sessionEvents: SessionEventRecorder,
    /** todo 存储（2026-11-19 改 Hilt 单例：与 AgentLoop 尾部快照共享同一实例）。 */
    private val todoStore: TodoStore,
) {

    /** 应用级作用域：不随任何 Activity / ViewModel 销毁。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * 并发闸门：同时最多跑几个会话的任务。
     *
     * 为什么需要（真问题）：跨会话原本**完全没有上限**——每开一个会话就多一条 SSE 长连接 +
     * 可能的重活（截图/命令/下载），手机上同时跑太多足以把内存和网络打爆，而且模型调用是**按量计费**的，
     * 用户可能没意识到自己在同时烧几份钱。
     *
     * 取 5（用户指定）：并行更宽裕，但仍有上限兜底；超出的任务 FIFO 排队，
     * 有空位就自动开跑（不会丢）。
     *
     * 用 kotlinx.coroutines 自带的 [Semaphore]（已在依赖里，零新增库），
     * 它是公平的、FIFO 等待——不会出现"后来的插队先跑"。
     */
    private val runSlots = kotlinx.coroutines.sync.Semaphore(permits = 5)

    private val tasks = SessionTaskController(scope)
    private val queueWrites = SessionWriteQueue(scope)
    private val queueLock = Any()
    private val queueTouched = HashSet<Long>()
    private val steers = ConcurrentHashMap<Long, QueuedMessage>()

    /**
     * 「编辑排队消息」后，这条消息重新发回来时应该插回的位置。
     * 之前是"删掉 → 重新追加到队尾"，导致只改内容也会把它排到最后（用户反馈）。
     */
    private val requeueAt = ConcurrentHashMap<Long, Int>()
    private val cancellingSet = Collections.synchronizedSet(HashSet<Long>())

    /**
     * 用户主动停止的会话（2026-10-31 协作式停止）：
     * 协作式路径不会再硬 cancel worker，所以 `SessionTaskController.outcome.cancelled` 可能为 false，
     * finish 必须自己保留"这是一次用户停止"的语义（不播完成音、不自动接续队列、UI 显示已停止）。
     */
    private val userStopped = Collections.synchronizedSet(HashSet<Long>())

    /**
     * 协作式停止的**硬取消 watchdog**：请求停止后 [StopPolicy.HARD_CANCEL_TIMEOUT_MS] 仍未退出
     * （工具不响应取消/卡在不可中断 IO）才真正 `worker.cancel()` 兜底。
     */
    private val stopWatchdogs = ConcurrentHashMap<Long, Job>()

    /** 由「立即发送」触发取消、允许 finish 后自动 start 的 steer 会话（R4-P1）。 */
    private val steerStartAfterCancel = Collections.synchronizedSet(HashSet<Long>())
    private val states = ConcurrentHashMap<Long, MutableStateFlow<ConversationRunState>>()
    private val handoffs = DurableQueueHandoff<QueuedMessage>(
        writes = queueWrites,
        lock = queueLock,
        visibleQueue = { flowOf(it).value.queued },
        saveQueue = { id, items -> conversations.saveQueued(id, items.map { it.toQueuedItem() }) },
        accept = { id, item, remaining ->
            conversations.acceptQueued(id, item.toQueuedItem(), remaining.map { it.toQueuedItem() })
        },
    )
    // 2026-11-19：todoStore 改 Hilt 注入单例（原来自建实例，AgentLoop 读不到进行中的 todo）。

    private val _completions = MutableSharedFlow<RunCompletion>(extraBufferCapacity = 32)

    /** 任务结束事件（成功/失败；取消不发）。 */
    val completions: SharedFlow<RunCompletion> = _completions

    init {
        // 上次进程被杀留下的"中断快照"：恢复进内存，界面会把清单重新显示出来
        // （带"上次任务中断"提示），用户说「继续」时能看清还剩几步。
        runCatching {
            todoStore.restoreInterrupted().forEach { (id, items) ->
                update(id) { it.copy(todos = items) }
            }
        }
        // 排队消息落库（P1-9）：进程死亡前没发出去的消息从库里恢复回内存队列。
        // **不自动开跑**——重启后审批状态、前台权限都已重置，让用户自己决定发出还是撤回。
        scope.launch {
            runCatching {
                conversations.listAllQueued().forEach { (convId, items) ->
                    if (items.isNotEmpty()) {
                        synchronized(queueLock) {
                            if (convId !in queueTouched && flowOf(convId).value.queued.isEmpty()) {
                                update(convId) { s ->
                                    s.copy(queued = items.map { QueuedMessage(it.text, it.images, it.files) })
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private val _restoredQueueItem = MutableSharedFlow<QueueItemRestored>(extraBufferCapacity = 8)

    /** 「编辑排队消息」回填输入框。 */
    val restoredQueueItem: SharedFlow<QueueItemRestored> = _restoredQueueItem

    // ---------- 查询 ----------

    fun state(conversationId: Long): StateFlow<ConversationRunState> = flowOf(conversationId)

    fun isRunning(conversationId: Long?): Boolean = conversationId != null && runRegistry.isRunning(conversationId)

    fun isCancelling(conversationId: Long?): Boolean = conversationId != null && conversationId in cancellingSet

    fun runningIds(): Set<Long> = runRegistry.running.value

    /** 仅 debug：记录每次发送的决策，用于排查"发了消息没反应"这类问题。 */
    private fun traceSend(conversationId: Long, line: String) {
        if (!com.mobileagent.BuildConfig.DEBUG) return
        runCatching {
            val f = java.io.File(context.getExternalFilesDir(null), "debug_send.txt")
            if (f.exists() && f.length() > 20_000) f.delete()
            val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
            f.appendText("$t conv=$conversationId $line" + "\n")
        }
    }

    private fun flowOf(id: Long): MutableStateFlow<ConversationRunState> =
        states.getOrPut(id) { MutableStateFlow(ConversationRunState(id)) }

    private fun update(id: Long, transform: (ConversationRunState) -> ConversationRunState) {
        flowOf(id).update(transform)
    }

    // ---------- 流式事件合批（2026-11-10 性能优化） ----------
    //
    // 用户反馈「聊天/思考时一顿一顿」。根因是 TextDelta / ToolOutput 每来一小段就发一次
    // StateFlow：ChatViewModel 的 18 路 combine、整列表合并和 Markdown 全文解析都会被重算。
    // 这里按会话把增量在内存里攒 48ms，最多 20Hz 刷一次界面；工具开始/结束等非增量事件
    // 到达前先同步冲刷，保证展示顺序与最终内容不丢（run 结束时也会强制冲刷）。

    private val streamLock = Any()
    private val pendingUpdates = HashMap<Long, MutableList<StreamDelta>>()
    private val streamFlushJobs = ConcurrentHashMap<Long, Job>()

    private fun enqueueStreamUpdate(conversationId: Long, delta: StreamDelta) {
        val incomingText = when (delta) {
            is StreamDelta.Text -> delta.text
            is StreamDelta.Thinking -> delta.text
            is StreamDelta.ToolOutput -> delta.chunk
        }
        if (incomingText.isEmpty()) return
        synchronized(streamLock) {
            val list = pendingUpdates.getOrPut(conversationId) { mutableListOf() }
            val last = list.lastOrNull()
            when {
                last is StreamDelta.Text && delta is StreamDelta.Text && last.step == delta.step ->
                    last.text += delta.text
                last is StreamDelta.Thinking && delta is StreamDelta.Thinking && last.step == delta.step ->
                    last.text += delta.text
                last is StreamDelta.ToolOutput && delta is StreamDelta.ToolOutput &&
                    last.callId == delta.callId -> last.chunk += delta.chunk
                else -> list.add(delta)
            }
        }
        if (streamFlushJobs[conversationId]?.isActive != true) {
            streamFlushJobs[conversationId] = scope.launch {
                delay(STREAM_FLUSH_INTERVAL_MS)
                flushStreamUpdates(conversationId)
            }
        }
    }

    /** 把缓冲里的文本/思考/工具输出一次性写进 live；只触发一次 StateFlow 更新。 */
    private fun flushStreamUpdates(conversationId: Long) {
        val batch = synchronized(streamLock) {
            pendingUpdates.remove(conversationId)?.toList().orEmpty()
        }
        streamFlushJobs.remove(conversationId)
        if (batch.isEmpty()) return
        update(conversationId) { st ->
            val live = st.live ?: return@update st
            val steps = applyStreamDeltas(live.steps, batch)
            val hasText = batch.any { it is StreamDelta.Text }
            if (hasText) {
                st.copy(status = "正在回答…", live = live.copy(steps = steps))
            } else {
                st.copy(live = live.copy(steps = steps))
            }
        }
    }

    private companion object {
        /** 流式合批间隔：48ms ≈ 20Hz，肉眼看仍连贯，但重算次数降到原来的 1/3～1/5。 */
        const val STREAM_FLUSH_INTERVAL_MS = 48L
    }

    private fun QueuedMessage.toQueuedItem() = com.mobileagent.data.repo.QueuedItem(text, images, files)

    /**
     * 排队队列的**唯一修改入口**（P1-9）：改内存 + 把新快照整体写库。
     *
     * 所有增删（入队 / 撤回 / 编辑 / 引导 / 立即发送 / 收尾清空）都必须走这里——
     * 只要有一处绕过，内存与库就会漂移，进程一死用户看到的消息就跟实际对不上。
     * 队列只有几条，全量重写最便宜也最不会错。
     */
    private fun mutateQueue(conversationId: Long, transform: (List<QueuedMessage>) -> List<QueuedMessage>) {
        synchronized(queueLock) {
            queueTouched.add(conversationId)
            val next = transform(flowOf(conversationId).value.queued)
            update(conversationId) { it.copy(queued = next) }
            handoffs.persist(conversationId)
        }
    }

    /** Reserve before hiding the source; every durable snapshot still includes it. */
    private fun takeQueued(conversationId: Long, index: Int): QueuedMessage? = synchronized(queueLock) {
        val item = flowOf(conversationId).value.queued.getOrNull(index) ?: return@synchronized null
        handoffs.reserve(conversationId, item)
        mutateQueue(conversationId) { list -> list.filterIndexed { i, _ -> i != index } }
        item
    }

    private fun returnQueued(conversationId: Long, item: QueuedMessage) = synchronized(queueLock) {
        handoffs.release(conversationId, item)
        mutateQueue(conversationId) { listOf(item) + it.filterNot { other -> other === item } }
    }

    // ---------- 发送 / 排队 / 停止 ----------

    /**
     * 发送一条消息。
     * 该会话已在运行 → 进入它自己的队列（不打断、不丢）；否则立刻开跑。
     */
    fun send(conversationId: Long, text: String, images: List<String> = emptyList(), files: List<FileAttachment> = emptyList()) = tasks.coordinate {
        val trimmed = text.trim()
        if (trimmed.isEmpty() && images.isEmpty() && files.isEmpty()) return@coordinate
        val item = QueuedMessage(trimmed, images, files)
        // The reservation covers waiting, execution, and cleanup. Never infer idleness
        // from a child job that may not exist yet or may have completed before cleanup.
        if (tasks.isBusy(conversationId) || tasks.isHeld(conversationId)) {
            val at = requeueAt.remove(conversationId)
            mutateQueue(conversationId) { list ->
                list.toMutableList().apply { add((at ?: size).coerceIn(0, size), item) }
            }
            traceSend(conversationId, "任务启动/运行/收尾中 → 已排队")
        } else {
            requeueAt.remove(conversationId)
            start(conversationId, item)
        }
    }

    private fun start(
        conversationId: Long,
        item: QueuedMessage,
    ) {
        val text = item.text
        val lease = synchronized(queueLock) {
            queueTouched.add(conversationId)
            handoffs.reserve(conversationId, item).also { handoffs.persist(conversationId) }
        }
        val startedAt = System.currentTimeMillis()
        var acquired = false
        var title = ""
        var preview = ""
        var soundEnabled = true
        val accepted = tasks.start(
            id = conversationId,
            onReserved = {
                runRegistry.markRunning(conversationId)
                // 新一轮开始：清掉上一轮遗留的协作式停止请求（否则会一开跑就被判"已请求停止"）。
                com.mobileagent.tools.RunContextHolder.clearStopRequest(conversationId)
                userStopped.remove(conversationId)
                stopWatchdogs.remove(conversationId)?.cancel()
                // 新一轮开始：清掉上一轮的执行深度解析结果，等 AgentLoop 的 LevelResolved 事件填。
                update(conversationId) {
                    it.copy(
                        running = true, cancelling = false, startAt = startedAt, agentLevel = null,
                        // 新一轮开始：上一轮的"已停止"标记作废
                        lastRunStopped = false,
                        // 上一轮的"未完成"提示也作废（本轮重新判定）
                        lastRunIncomplete = null,
                        // 新一轮开始：上一轮的计划确认条作废（2026-11-02 计划模式改造）。
                        planReadyGoal = "", planReadySteps = emptyList(),
                        // 上一轮的"预计下一次"投影也作废：本轮还没拿到真实 usage 前不应显示旧投影。
                        projectedTokens = null,
                    )
                }
            },
            work = {
                try {
                    // Persist the request before waiting for a parallelism slot, so stopping
                    // a queued task still leaves the user's original request in history.
                    // Complete the small write once begun, so cancellation cannot make
                    // cleanup mistake an inserted request for an unsaved one.
                    val frozen = withContext(NonCancellable) {
                        val count = conversations.countMessages(conversationId)
                        handoffs.commit(conversationId, lease)
                        count
                    }
                    currentCoroutineContext().ensureActive()
                    if (runSlots.availablePermits <= 0) {
                        update(conversationId) { it.copy(status = "已有其他任务在跑，排队中…") }
                    }
                    runSlots.acquire()
                    acquired = true
                    update(conversationId) {
                        it.copy(
                            status = "准备中…",
                            live = LiveRunState(startCount = frozen + 1, steps = emptyList()),
                            lastRunError = null,
                        )
                    }
                    // 轮开始：清空上一轮交付物/改动摘要，并记下工作区 git 基线（非 git/失败自动跳过）。
                    val runWorkspace = runCatching {
                        conversations.getConversation(conversationId)?.workspacePath
                    }.getOrNull()
                    DeliverablesStore.clear(conversationId)
                    WorkspaceChanges.clearLatest(conversationId)
                    runCatching { workspaceChanges.begin(conversationId, runWorkspace) }
                    AgentForegroundService.start(context)
                    agentLoop.run(conversationId, text, resolveSkills(text)).collect { event ->
                        reduce(conversationId, event)
                    }
                    // 模型流结束：把合批缓冲里最后一段文本/工具输出刷出去，避免丢掉结尾。
                    flushStreamUpdates(conversationId)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (failure: Throwable) {
                    // Wave2-B：英文异常在上报前就本地化成中文可操作提示（DB 里也存中文，
                    // 任务看板/通知拿到的是同一份用户可读文案）。
                    val message = FailureText.localize(failure.message)
                    conversations.addErrorMessage(conversationId, message)
                    reduce(conversationId, AgentEvent.RunFailed(message))
                }
            },
            cleanup = {
                // SessionTaskController runs this under NonCancellable and stopAndJoin
                // waits for it, including a task cancelled before work/acquire started.
                try {
                    // 2026-11-10：未完成（partial）时保留清单供「继续」；只有真正 completed 才清空。
                    val endStatus = runCatching {
                        RunJournalStore.snapshot(context, conversationId)?.status
                    }.getOrNull() ?: "completed"
                    todoStore.onRunEnded(conversationId, endStatus)
                    title = runCatching { conversations.getConversation(conversationId)?.title }.getOrNull().orEmpty()
                    preview = runCatching {
                        conversations.listMessages(conversationId)
                            .lastOrNull { it.role == MessageRole.ASSISTANT }?.content.orEmpty()
                    }.getOrDefault("")
                    soundEnabled = runCatching { settings.settings.first().soundEnabled }.getOrDefault(true)
                    runCatching { scheduleManager.reschedule() }
                    // 轮结束：工作区改动摘要 + 交付文件 → 会话事件日志（旁路；失败不影响收尾）。
                    runCatching {
                        val summary = workspaceChanges.finish(conversationId)
                        if (summary != null) {
                            WorkspaceChanges.putLatest(conversationId, summary)
                            sessionEvents.record(
                                conversationId,
                                "workspace_changes",
                                buildJsonObject {
                                    put("turn", summary.turn)
                                    put("cwd", summary.cwd)
                                    put("total", summary.total)
                                    put("added", summary.added)
                                    put("deleted", summary.deleted)
                                    putJsonArray("files") {
                                        summary.files.forEach { file ->
                                            add(
                                                buildJsonObject {
                                                    put("path", file.path)
                                                    put("display", file.display)
                                                    put("added", file.added)
                                                    put("deleted", file.deleted)
                                                    if (file.binary) put("binary", true)
                                                    if (file.oversized) put("oversized", true)
                                                },
                                            )
                                        }
                                    }
                                },
                            )
                        }
                        val presented = DeliverablesStore.list(conversationId)
                        if (presented.isNotEmpty()) {
                            sessionEvents.record(
                                conversationId,
                                "presented_files",
                                buildJsonObject {
                                    putJsonArray("files") {
                                        presented.forEach { file ->
                                            add(
                                                buildJsonObject {
                                                    put("path", file.path)
                                                    file.description?.let { put("description", it) }
                                                },
                                            )
                                        }
                                    }
                                },
                            )
                        }
                        // P0.3：轮末「交付/改动」卡片的读模型，**无论本轮有没有产物都写一条**。
                        // 空事件不是噪声：它是"本轮没交付、也没改文件"的明确结论，
                        // App 重启后读到它才不会把上一轮的旧卡片重新摆出来（压掉过期数据）。
                        // UI 侧只经 TurnArtifactsRepository 读这条事件 / 内存 store（单一读取路径）。
                        sessionEvents.record(
                            conversationId,
                            TurnArtifactsCodec.EVENT_TYPE,
                            TurnArtifactsCodec.encode(summary, presented),
                        )
                    }
                } finally {
                    if (acquired) runSlots.release()
                }
            },
            onFinished = { outcome, allowContinuation ->
                finish(conversationId, outcome.cancelled, allowContinuation, title, preview, soundEnabled)
            },
        )
        // A concurrent sender may have reserved the session first. Keep this message.
        if (!accepted) returnQueued(conversationId, item)
    }

    /** Runs without suspension after the full lifecycle releases its reservation. */
    private fun finish(
        conversationId: Long,
        wasCancelled: Boolean,
        allowContinuation: Boolean,
        title: String,
        preview: String,
        soundEnabled: Boolean,
    ) {
        cancellingSet.remove(conversationId)
        // 2026-10-31 协作式停止：worker 不会被硬 cancel，SessionTaskController 看不到取消；
        // 这里消费"用户主动停止"标记，把它并进 cancelled 语义（不播完成音、不自动接续队列）。
        val stoppedByUser = userStopped.remove(conversationId)
        val cancelled = wasCancelled || stoppedByUser
        stopWatchdogs.remove(conversationId)?.cancel()
        com.mobileagent.tools.RunContextHolder.clearStopRequest(conversationId)
        update(conversationId) {
            it.copy(
                running = false,
                cancelling = false,
                startAt = 0L,
                status = "准备中…",
                live = null,
                compacting = false,
                todos = todoStore.forConversation(conversationId),
                lastRunStopped = cancelled,
            )
        }
        val activelyViewing = viewing.isViewing(conversationId) && com.mobileagent.util.AppForeground.isForeground
        runRegistry.markDone(conversationId, userViewing = activelyViewing || cancelled)
        if (!cancelled) {
            runCatching { CompletionSignal.play(context = context, withSound = soundEnabled) }
            _completions.tryEmit(RunCompletion(conversationId, title, preview, activelyViewing))
            // 2026-11-08 发布前验收修复：后台完成时**由运行层直接发系统通知**，不再只依赖
            // UI 层的 RunNoticeViewModel 收集器（真机复现：App 退后台后任务完成，通知与日志都没有，
            // 用户不知道结果/是否需要审批）。同一 tag/id 幂等，界面层再发也不会重复。
            if (!activelyViewing && !com.mobileagent.util.AppForeground.isForeground) {
                runCatching {
                    com.mobileagent.util.AgentNotifications.notifyDone(
                        context = context,
                        conversationId = conversationId,
                        conversationTitle = title,
                        preview = preview,
                    )
                }
            }
        }

        // Guidance is registered synchronously and only saved by the active worker.
        // Any guidance it did not consume remains a visible queued message, including
        // the first item (previously lost whenever a different queued message ran next).
        val steer = steers.remove(conversationId)
        // The handoff owns durable sources, including guidance already drained by a
        // worker that failed while persisting it. Never reconstruct accepted messages.
        val legacyGuidance = guidance.drain(conversationId).filter { it.persist == null && !it.saved }
        synchronized(queueLock) {
            val pending = handoffs.releaseUncommitted(conversationId, except = steer) +
                legacyGuidance.map { QueuedMessage(it.text, it.images, it.files) }
            if (pending.isNotEmpty()) {
                mutateQueue(conversationId) { queued -> pending + queued.filterNot { q -> pending.any { it === q } } }
            }
        }
        val persistenceFailed = handoffs.takeFailure(conversationId)
        val allowSteerStart = steerStartAfterCancel.remove(conversationId)
        if (!allowContinuation || persistenceFailed) {
            // Deletion/editing uses stopAndJoin: no replacement task may escape it.
            // Storage failure also pauses the queue, rather than retrying forever.
            if (steer != null) returnQueued(conversationId, steer)
        } else if (steer != null) {
            // R4-P1：只有「立即发送」触发的取消才自动接着跑这条 steer；
            // 用户主动 stop/stopAll 不应让任务自己重启（steer 已在 stop 里退回队列）。
            if (RunStopPolicy.shouldStartSteerAfterCancel(cancelled, allowSteerStart)) {
                start(conversationId, steer)
            } else {
                returnQueued(conversationId, steer)
            }
        } else if (!cancelled) {
            takeQueued(conversationId, 0)?.let { next ->
                start(conversationId, next)
            }
        }
        // Ordinary stop pauses the existing queue instead of deleting user messages.
        if (!tasks.hasTasks()) AgentForegroundService.stop(context)

        // 2026-10-30 用户要求：验证类设施**用完自动收掉** —— 任务一结束就关闭后台虚拟屏
        // 和内置浏览器预览会话，避免聊天流里残留上一轮任务的预览卡。
        // 2026-10-30 修（多会话并行误关）：两者都是应用级单例，以前无条件关闭会让
        // "最后一个收尾的任务"关掉别的会话正在用的预览。现在按归属关闭：
        // 还有别的任务在跑时只关本会话拥有的；全部任务结束后再统一收尾。
        scope.launch {
            val noMoreTasks = !tasks.hasTasks()
            runCatching {
                val vd = com.mobileagent.execution.VirtualDisplaySession.instance
                if (vd != null) {
                    if (noMoreTasks) vd.close() else vd.closeIfOwnedBy(conversationId)
                }
            }
            runCatching {
                if (noMoreTasks) com.mobileagent.browser.BrowserSession.close()
                else com.mobileagent.browser.BrowserSession.closeIfOwnedBy(conversationId)
            }
        }
    }

    /** 撤回一条排队中的消息。 */
    fun removeQueued(conversationId: Long, index: Int) = tasks.coordinate {
        mutateQueue(conversationId) { list -> list.filterIndexed { i, _ -> i != index } }
    }

    /**
     * 计划模式：用户点「开始执行」或「调整计划」后清掉确认条（2026-11-02）。
     * 不清聊天记录，只清运行态里的 planReady 字段。
     */
    fun clearPlanReady(conversationId: Long) = tasks.coordinate {
        update(conversationId) { it.copy(planReadyGoal = "", planReadySteps = emptyList()) }
    }

    /**
     * 计划模式：用户在确认卡上点了选项（含「按此计划执行」）→ 放行本轮剩余步骤的写操作。
     * 2026-11-02 计划模式改造：确认动作必须真的让后续执行生效。
     */
    fun markPlanConfirmed(conversationId: Long?) {
        com.mobileagent.tools.RunModeHolder.markPlanConfirmed(conversationId)
    }

    /** 立即发送某条排队消息（打断当前任务，把它作为下一条立刻执行）。 */
    fun sendQueuedNow(conversationId: Long, index: Int) = tasks.coordinate {
        val item = takeQueued(conversationId, index) ?: return@coordinate
        if (tasks.isHeld(conversationId)) {
            returnQueued(conversationId, item)
        } else if (tasks.isBusy(conversationId)) {
            // A second "send now" during cancellation must not silently replace the
            // first selection: the newest goes next, the previous stays queued.
            steers.put(conversationId, item)?.let { previous ->
                returnQueued(conversationId, previous)
            }
            // R4-P1：只有"立即发送"触发的取消才允许 finish 后自动 start 这条 steer；
            // 用户主动 stop 会丢弃它（见 stop/stopAll），避免"点了停止任务又自己跑起来"。
            steerStartAfterCancel.add(conversationId)
            cancelCurrent(conversationId)
        } else {
            start(conversationId, item)
        }
    }

    /** 引导在下一步保存并进入模型上下文；没有脱离任务生命周期的数据库写入。 */
    /**
     * 运行中「方向不对」快捷纠正：把一句话作为 steering 插入当前任务，不打断工具执行。
     * 消息会由 AgentLoop 在下一步落库（带【方向纠正】前缀），模型下一步就能改道。
     */
    fun steer(conversationId: Long, text: String): Boolean {
        val body = text.trim()
        if (body.isBlank()) return false
        if (!runRegistry.isRunning(conversationId)) return false
        if (conversationId in cancellingSet) return false
        guidance.offer(
            conversationId,
            com.mobileagent.agent.GuidanceQueue.formatCorrection(body),
            emptyList(),
            emptyList(),
        )
        return true
    }

    fun guideQueued(conversationId: Long, index: Int) = tasks.coordinate {
        val item = takeQueued(conversationId, index) ?: return@coordinate
        if (tasks.isBusy(conversationId) && conversationId !in cancellingSet) {
            // No suspension between deciding ownership and handing off guidance.
            // If the model just finished, finish() will put it back into the queue.
            val lease = handoffs.reserve(conversationId, item)
            guidance.offer(conversationId, item.text, item.images, item.files, persist = {
                handoffs.commit(conversationId, lease)
                Unit
            })
        } else if (tasks.isBusy(conversationId) || tasks.isHeld(conversationId)) {
            returnQueued(conversationId, item)
        } else {
            start(conversationId, item)
        }
    }

    /** 编辑一条排队消息：从队列移除并把内容（含附件）回填输入框。 */
    fun editQueued(conversationId: Long, index: Int) = tasks.coordinate {
        val item = flowOf(conversationId).value.queued.getOrNull(index) ?: return@coordinate
        mutateQueue(conversationId) { list -> list.filterIndexed { i, _ -> i != index } }
        requeueAt[conversationId] = index
        _restoredQueueItem.tryEmit(QueueItemRestored(item))
        Unit
    }

    private fun cancelCurrent(conversationId: Long) {
        cancellingSet.add(conversationId)
        update(conversationId) { it.copy(cancelling = true) }
        // Cancel the worker first; completing a gate first could resume another tool.
        tasks.cancel(conversationId) {
            approvalGate.cancelAll(conversationId)
            questionGate.cancelAll(conversationId)
        }
    }

    /**
     * 协作式停止（2026-10-31，P0 取消竞态根因修复）：**先请求、不立即硬取消**。
     *
     * 真机证据（用户 1.txt）：点暂停 → 硬取消 → `AgentLoop$run$1.invokeSuspend` 在
     * "已挂 JobCancellationException"状态下被 ART 解释器继续执行并越界 → SIGABRT。
     * 现在改为：置 `RunContextHolder.requestStop()` 标志 → AgentLoop 在安全边界
     * （每步开始/流式每个事件/工具批次边界/收尾前）自己抛 CancellationException，
     * 状态机正常退出；只有 15s 内没退出才用 watchdog 硬取消兜底。
     *
     * 语义与旧实现一致的部分：`cancelling` 立即置 true（UI 立刻显示"停止中"）、
     * 立即完成审批/提问 gate（否则等 gate 的步骤永远走不到边界）、
     * 队列暂停（[finish] 仍按"被取消"处理，不自动接续）。
     */
    private fun requestCooperativeStop(conversationId: Long) {
        cancellingSet.add(conversationId)
        update(conversationId) { it.copy(cancelling = true) }
        userStopped.add(conversationId)
        // 1) 请求停止：AgentLoop 在下一个安全边界抛 CancellationException（走既有收尾链路）。
        com.mobileagent.tools.RunContextHolder.requestStop(conversationId)
        // 2) 唤醒正在等审批/提问的步骤：它们阻塞在 gate 上，不会自己走到边界。
        //    这是旧 stop 的行为（硬取消后立刻 cancelAll），这里提前到硬取消之前，
        //    让等待中的步骤以"取消结果"返回，再由边界检查退出。
        approvalGate.cancelAll(conversationId)
        questionGate.cancelAll(conversationId)
        // 3) 超时兜底：15s 仍未退出（工具不响应取消/卡在不可中断 IO）才硬取消。
        stopWatchdogs.remove(conversationId)?.cancel()
        stopWatchdogs[conversationId] = scope.launch {
            try {
                delay(StopPolicy.HARD_CANCEL_TIMEOUT_MS)
                if (tasks.isBusy(conversationId)) {
                    tasks.cancel(conversationId) {
                        approvalGate.cancelAll(conversationId)
                        questionGate.cancelAll(conversationId)
                    }
                    // 2026-11-08 晚真机 bug：硬取消后任务仍可能卡在不可中断 IO，界面永远
                    // "正在停止 · 等待当前步骤返回"。再等一段仍不结束就强制释放会话状态，
                    // 让用户能继续发消息（后台协程可能稍后才真正退出，但不再锁 UI/队列）。
                    delay(StopPolicy.FORCE_RELEASE_TIMEOUT_MS)
                    if (tasks.isBusy(conversationId)) {
                        tasks.forceRelease(conversationId) {
                            approvalGate.cancelAll(conversationId)
                            questionGate.cancelAll(conversationId)
                        }
                    }
                }
            } finally {
                stopWatchdogs.remove(conversationId)
            }
        }
    }

    /** 停止当前任务；保留尚未发送的排队消息，方便继续/编辑/撤回。 */
    fun stop(conversationId: Long) = tasks.coordinate {
        if (tasks.isBusy(conversationId)) {
            // R4-P1：用户主动停止 = 放弃"立即发送"选中的下一条，避免 finish 后自动重启任务。
            // 即使已经在取消中也要清（sendQueuedNow 可能在取消窗口里登记了新的 steer）。
            steers.remove(conversationId)?.let { returnQueued(conversationId, it) }
            steerStartAfterCancel.remove(conversationId)
            // 2026-10-31：改成协作式停止（先请求、15s 超时才硬取消），见 [requestCooperativeStop]。
            if (conversationId !in cancellingSet) requestCooperativeStop(conversationId)
        }
    }

    /**
     * 通知栏「停止」：停掉**所有**正在跑的会话任务（多会话并行时一次全停），返回停了几条。
     *
     * 为什么需要：以前通知 action 只 stopSelf()——前台服务没了，但 AgentLoop 还在后台烧 token，
     * 用户以为停了（R2 审计 C-12）。现在由 [AgentForegroundService] 直接调用这里。
     */
    fun stopAll(): Int {
        val ids = runRegistry.running.value
        ids.forEach { stop(it) }
        return ids.size
    }

    /** 等执行、收尾和排队持久化全部结束；期间禁止自动续发（删除/编辑前调用）。 */
    /**
     * 失败重试（任务看板用）：删掉最后一条用户消息及其后内容，用原文/附件重发。
     * 逻辑与 ChatViewModel.retryLast 一致，但放在应用级 RunCoordinator 里，
     * 这样看板不需要依赖聊天页 ViewModel，也不引入新的任务存储。
     */
    suspend fun retryLast(conversationId: Long): Boolean {
        val lastUser = runCatching {
            conversations.listMessages(conversationId).lastOrNull { it.role == MessageRole.USER }
        }.getOrNull() ?: return false
        val images = com.mobileagent.data.repo.MessageAttachments.parseImages(lastUser.attachmentsJson)
        val files = com.mobileagent.data.repo.MessageAttachments.parseFiles(lastUser.attachmentsJson)
        if (lastUser.content.isBlank() && images.isEmpty() && files.isEmpty()) return false
        stopAndJoin(conversationId)
        conversations.deleteFrom(conversationId, lastUser.id)
        send(conversationId, lastUser.content, images, files)
        return true
    }

    suspend fun stopAndJoin(conversationId: Long) {
        tasks.coordinate {
            if (tasks.isBusy(conversationId)) {
                cancellingSet.add(conversationId)
                update(conversationId) { it.copy(cancelling = true) }
            }
            // 强动作（删除/编辑/重试）：取消协作式停止的 watchdog，直接走硬取消 + join，
            // 语义与重做前一致（不能等 15s 兜底，调用方马上要改数据）。
            stopWatchdogs.remove(conversationId)?.cancel()
        }
        tasks.cancelAndJoin(
            conversationId,
            afterCancel = {
                approvalGate.cancelAll(conversationId)
                questionGate.cancelAll(conversationId)
            },
            afterStopped = { queueWrites.awaitIdle(conversationId) },
        )
        tasks.coordinate { /* 队列保持暂停：用户主动停止后绝不自动重启（2026-11-02） */ }
        userStopped.remove(conversationId)
        com.mobileagent.tools.RunContextHolder.clearStopRequest(conversationId)
    }

    /** 会话被删除时清掉它的运行状态（调用方已经 stopAndJoin）。 */
    fun forget(conversationId: Long) = tasks.coordinate {
        todoStore.clear(conversationId)
        guidance.clear(conversationId)
        steers.remove(conversationId)
        requeueAt.remove(conversationId)
        // 协作式停止的残留：watchdog、用户停止标记、停止请求都要清，避免影响以后同 id 的会话。
        stopWatchdogs.remove(conversationId)?.cancel()
        userStopped.remove(conversationId)
        com.mobileagent.tools.RunContextHolder.clearStopRequest(conversationId)
        handoffs.clear(conversationId)
        mutateQueue(conversationId) { emptyList() }
        // 合批缓冲也要清，避免删会话后残留文本在下次同 id 打开时闪出来。
        synchronized(streamLock) { pendingUpdates.remove(conversationId) }
        streamFlushJobs.remove(conversationId)?.cancel()
        flowOf(conversationId).value = ConversationRunState(conversationId)
    }

    // ---------- 实时事件归集 ----------

    /** 事件写入 live；会话状态是唯一数据源，界面按会话订阅。 */
    private fun reduce(conversationId: Long, event: AgentEvent) {
        // 非流式增量事件先冲刷缓冲：保证「文本/工具输出 → 工具结束/下一步」的展示顺序，
        // 也保证 RunFailed 等收尾事件看到完整的 live。
        if (event !is AgentEvent.TextDelta &&
            event !is AgentEvent.ThinkingDelta &&
            event !is AgentEvent.ToolOutput
        ) {
            flushStreamUpdates(conversationId)
        }
        val current = flowOf(conversationId).value.live
        when (event) {
            is AgentEvent.ThinkingDelta -> {
                enqueueStreamUpdate(conversationId, StreamDelta.Thinking(event.step, event.delta))
            }

            is AgentEvent.TextDelta -> {
                enqueueStreamUpdate(conversationId, StreamDelta.Text(event.step, event.delta))
            }

            is AgentEvent.ToolStarted -> {
                val c = current ?: LiveRunState(0, emptyList())
                val steps = c.steps.toMutableList()
                val card = ToolCard(event.callId, event.name, event.args, ToolStatus.RUNNING, null, null)
                val idx = steps.indexOfLast { it.step == event.step }
                if (idx >= 0) {
                    steps[idx] = steps[idx].copy(tools = steps[idx].tools + card)
                } else {
                    steps.add(LiveStep(event.step, "", "", listOf(card)))
                }
                update(conversationId) {
                    // 带上"在跑什么"（命令/网址/路径的一小段）：跑了很久的命令，
                    // 用户一眼就能看懂，而不是只看到工具名发呆
                    it.copy(
                        status = "正在执行 " + ToolStatusLabel.label(event.name, event.args),
                        live = c.copy(steps = steps),
                    )
                }
            }

            is AgentEvent.ToolOutput -> {
                // 工具输出（尤其云端上传/编译日志）也合批，避免每 4KB 一次全界面重算。
                enqueueStreamUpdate(conversationId, StreamDelta.ToolOutput(-1, event.callId, event.chunk))
            }

            is AgentEvent.TodoUpdated -> {
                todoStore.onUpdate(conversationId, event.items)
                update(conversationId) { it.copy(todos = event.items) }
            }

            is AgentEvent.PlanReady -> {
                // 计划模式：本轮只读探查结束、已产出计划，等用户点「开始执行」。
                update(conversationId) {
                    it.copy(planReadyGoal = event.goal, planReadySteps = event.steps)
                }
            }

            is AgentEvent.ToolFinished -> {
                val c = current ?: return
                val steps = c.steps.toMutableList()
                val idx = steps.indexOfLast { it.step == event.step }
                if (idx >= 0) {
                    steps[idx] = steps[idx].copy(
                        tools = steps[idx].tools.map { card ->
                            if (card.key == event.callId) {
                                card.copy(
                                    status = if (event.ok) ToolStatus.OK else ToolStatus.FAILED,
                                    output = event.outputPreview,
                                    elapsedMs = event.elapsedMs,
                                )
                            } else {
                                card
                            }
                        },
                    )
                    // 2026-11-10：工具结束后状态行不再停在「正在执行 xxx」（否则模型思考期间
                    // 用户会看到"正在执行 search_code"且秒数一直涨，误以为卡死/绕圈）。
                    // 同批还有并行工具在跑时保留原状态，全部结束才改「思考中…」。
                    val anyRunning = steps.any { s -> s.tools.any { it.status == ToolStatus.RUNNING } }
                    update(conversationId) { state ->
                        state.copy(
                            status = if (anyRunning) state.status else "模型响应中…",
                            live = c.copy(steps = steps),
                        )
                    }
                }
            }

            // 2026-10-28 用户真机反馈：状态行里出现"已提醒模型评…"这种被截断的内部提示，很违和。
            // 状态行只应显示"正在做什么"（思考/执行工具/停止中）；内部 notice 不再覆盖它。
            // 执行深度由 LevelResolved 更新到顶栏徽章；其它 notice 仍可通过日志/审计排查。
            //
            // 2026-11-12 例外（用户反馈"命令跑一两个小时卡在一个地方不动"）：
            // 「上游无响应，正在重连…」这类**连接层**提示必须放行到状态行。
            // 原来这里无条件丢弃 → 模型静默重连期间（单步最长 20 分钟）界面一个字都不变，
            // 用户看到的就是"卡死"。只放行连接/重连这一类，其它内部 notice 仍不覆盖状态行。
            is AgentEvent.RunNotice -> {
                val noticeText = event.message
                if (shouldSurfaceNotice(noticeText)) {
                    update(conversationId) { it.copy(status = noticeText) }
                }
            }

            // 2026-11-10 A5：阶段明细（已读取技能 / 已准备工具 / 模型响应中）。
            // 只更新状态行文案，让等待可感知；不改耗时与业务状态（additive）。
            is AgentEvent.Stage -> update(conversationId) {
                it.copy(status = event.text)
            }

            // 执行深度的实际解析结果（自动档尤其需要）：放进运行态，UI 常驻显示，
            // 不再只靠 RunNotice 在状态行里闪一下就被"正在执行 xxx"覆盖。
            is AgentEvent.LevelResolved -> update(conversationId) {
                it.copy(
                    agentLevel = AgentLevelRuntime(
                        requested = event.requested,
                        effective = event.effective,
                        escalated = event.escalated,
                        downgraded = event.downgraded,
                    ),
                )
            }

            // 截图：落库由 AgentLoop 的回调完成，这里只把状态行改一下，让用户知道"它刚看了一眼屏幕"
            is AgentEvent.ScreenshotTaken -> update(conversationId) {
                it.copy(status = if (event.caption.isBlank()) "已截图" else "已截图：${event.caption}")
            }

            is AgentEvent.ContextUsage -> update(conversationId) {
                it.copy(
                    contextWindow = event.contextWindow,
                    promptTokens = event.promptTokens,
                    cachedTokens = event.cachedTokens,
                )
            }

            // 运行中的上下文压力投影（TokenMeter，参考值）：只更新"预计下一次"，
            // 真值锚点仍由 ContextUsage 维护（一个值一个事实）。
            is AgentEvent.ContextPressureEstimate -> update(conversationId) {
                it.copy(
                    projectedTokens = event.projectedTokens,
                    contextWindow = if (event.contextWindow > 0) event.contextWindow else it.contextWindow,
                )
            }

            is AgentEvent.CompactionStarted -> update(conversationId) {
                fun k(n: Int) = if (n >= 1000) (n / 1000).toString() + "k" else n.toString()
                val text = when (event.reason) {
                    // 上游已经明确拒绝：本地窗口声明可能偏大，不能说成“本地接近上限”。
                    "overflow" -> "上游提示上下文超限（本地窗口设置可能偏大），正在压缩历史后重试…"
                    "precompact" -> "历史放不下当前窗口，正在压缩成摘要后继续…"
                    else -> "上下文已用 " + k(event.usedTokens) + " / 压缩线 " + k(event.thresholdTokens) +
                        "（窗口 " + k(event.contextWindow) + "），正在自动压缩…"
                }
                it.copy(compacting = true, status = text)
            }

            // 2026-11-05（用户反馈“压完还是 100%”）：压缩完成后必须把「上次请求实际用量」作废。
            // 它是压缩**之前**那一次请求的体积，历史已换成摘要+尾窗，继续用它显示/判断就会永远停在
            // 压缩前的 80%/100%。清成 null 后界面改用压缩后的估算值，等下一次真实请求再填回来。
            is AgentEvent.CompactionDone -> update(conversationId) {
                it.copy(compacting = false, promptTokens = null, cachedTokens = null, projectedTokens = null)
            }

            is AgentEvent.CompactionFailed -> update(conversationId) {
                it.copy(compacting = false)
            }

            is AgentEvent.LongRunWarning -> update(conversationId) {
                it.copy(status = "已连续执行 ${event.step} 步仍在继续（如异常可点停止）")
            }

            is AgentEvent.RunFailed -> update(conversationId) {
                // 任务看板直接展示这段文案 → 统一本地化
                it.copy(lastRunError = FailureText.localize(event.message), lastRunIncomplete = null)
            }

            is AgentEvent.RunCompleted -> update(conversationId) {
                it.copy(lastRunError = null, lastRunIncomplete = null)
            }

            // 2026-11-10：本轮没真正完成（计划/待办未收口或缺强验收）。
            // 持久 NOTICE 由 AgentLoop 写入聊天；这里把提示留在运行态，界面可常驻显示。
            is AgentEvent.RunIncomplete -> update(conversationId) {
                it.copy(lastRunError = null, lastRunIncomplete = event.message)
            }

            is AgentEvent.StepFinished -> Unit
        }
    }

    /**
     * 解析用户 `/技能` 显式调用（2026-11-20：支持一次多个，如 `/frida-workflow /apk-triage`）。
     * 返回按书写顺序、最多 3 个已启用技能；找不到的名字忽略（模型可再用 use_skill 查）。
     */
    private suspend fun resolveSkills(text: String): List<SkillEntity> = runCatching {
        val names = SkillInvocation.parseNames(text)
        if (names.isEmpty()) return@runCatching emptyList()
        val enabled = skills.listEnabled()
        names.mapNotNull { want ->
            enabled.firstOrNull { it.name.equals(want, ignoreCase = true) }
                ?: enabled.firstOrNull { it.name.contains(want, ignoreCase = true) }
        }.distinctBy { it.name.lowercase() }
    }.getOrDefault(emptyList())
}

/**
 * 失败文案本地化（Wave2-B，纯函数，可单测）。
 *
 * 背景：模型/网络层抛出的异常多为英文（`HTTP 401: Incorrect API key provided: sk-...`、
 * `context_length_exceeded`、`timeout`…），直接落进聊天记录时用户既看不懂也不知道下一步做什么。
 * 这里做两件事：
 * 1. 常见错误 → 中文「原因 + 具体动作」（登录/换渠道/稍后重试/换更大窗口模型…）；
 * 2. 已经是中文的提示（AgentLoop 自己写的可读文案）原样保留，不重复加工。
 *
 * 注意：**不吞原始信息**——未知错误会在末尾保留脱敏后的原文片段，方便用户反馈/排查。
 */
internal object FailureText {

    private val CJK = Regex("[\\u4e00-\\u9fff]")

    private const val RAW_LIMIT = 160

    fun localize(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) {
            return "未知错误：请重试；反复失败请到「我的 → 模型与渠道」检查配置，或换一个模型/渠道。"
        }
        // AgentLoop 已经写了中文可读文案（含可操作建议）：原样保留；
        // 但兜底脱敏必须做——结构化总结里可能夹着供应商原始异常（含 Key/Bearer）。
        // 已脱敏文本（[已脱敏] 占位）不会被二次改写，幂等。
        if (CJK.containsMatchIn(text)) return redact(text)

        val lower = text.lowercase()
        return when {
            listOf("http 401", "unauthorized", "invalid api key", "incorrect api key", "invalid_api_key")
                .any { lower.contains(it) } ->
                "鉴权失败：API Key 无效或已过期。请到「我的 → 模型与渠道」检查 Base URL / Key，" +
                    "或切换一条可用渠道后重试。"

            listOf("http 403", "forbidden").any { lower.contains(it) } ->
                "访问被拒绝：可能是账号权限、地区限制或渠道限制。请切换渠道/账号后重试。"

            listOf("http 429", "rate limit", "too many requests", "quota", "insufficient_quota")
                .any { lower.contains(it) } ->
                "请求被限流或额度不足：请等 1-2 分钟再试，或切换到备用渠道/模型。"

            listOf(
                "context_length_exceeded", "context length", "maximum context", "context window",
                "too many tokens", "prompt is too long", "input is too long", "exceeds the maximum",
            ).any { lower.contains(it) } ->
                "上下文超出模型窗口：已尝试压缩仍失败。请换更大窗口的模型，或新建会话后重试。"

            listOf("timeout", "timed out", "deadline exceeded", "read timeout").any { lower.contains(it) } ->
                "网络超时：请检查网络/代理后重试；如果是长命令，请在工具参数里加大 timeout_ms。"

            listOf(
                "unable to resolve host", "unknownhost", "failed to connect", "connection refused",
                "network is unreachable", "econnrefused", "connect timed out", "no address associated",
            ).any { lower.contains(it) } ->
                "网络不可达：请检查网络连接（或代理）后重试。"

            // 2026-11-08 用户反馈：网络证书校验失败直接显示 java.security.cert... 用户看不懂。
            // 常见于代理抓包(MITM)/公司网络/系统时间错误；给可操作的说明，不暴露原始异常。
            listOf("certpathvalidator", "trust anchor", "certification path", "sslhandshake", "certificate pinning").any { lower.contains(it) } ->
                "安全连接失败：网络证书校验没通过。常见原因是手机开了代理/抓包工具拦截 HTTPS、" +
                    "公司网络证书或系统时间不对。请关闭代理的 HTTPS 拦截、校准时间，或换一个网络后重试。"

            listOf("http 500", "http 502", "http 503", "http 504", "internal server error",
                "bad gateway", "service unavailable", "gateway timeout").any { lower.contains(it) } ->
                "上游服务暂时不可用：请稍后重试，或切换备用渠道。"

            lower.contains("http 400") ->
                "请求被模型服务拒绝（400）：常见原因是消息格式/工具参数不被该模型支持。" +
                    "可尝试重试、换模型，或把原始错误反馈给开发者。"

            lower.contains("cancel") -> "任务已停止。"

            else -> "执行出错：" + redact(text).take(RAW_LIMIT) +
                "（可重试；反复失败请换模型/渠道，或把这段错误反馈给开发者）"
        }
    }

    /** 去掉可能的 Key/Bearer/request id 片段后再展示。 */
    internal fun redact(text: String): String =
        com.mobileagent.util.SensitiveRedactor.redact(text).orEmpty()
}

/**
 * 通知栏「停止」之后要不要让前台服务退出（纯函数，可单测）。
 *
 * 语义：先停任务，保留前台服务让 RunCoordinator 完成收尾（工具取消/队列持久化/通知清理），
 * 只有在**没有任务在跑**时才允许 stopSelf——避免"服务没了但 Agent 还在跑"。
 */
internal object FgsStop {
    fun shouldStopService(runningIds: Set<Long>): Boolean = runningIds.isEmpty()
}

/**
 * "任务取消后是否要自动执行 pending steer（立即发送选中的下一条）"（纯函数，可单测）。
 *
 * R4-P1 状态机修复：旧实现无条件 start，导致用户点「停止」后任务自己又跑起来。
 * 现在只有**不是用户主动停止**（send-now 触发的取消）才允许自动接续。
 */
internal object RunStopPolicy {
    fun shouldStartSteerAfterCancel(wasCancelled: Boolean, allowAfterCancel: Boolean): Boolean =
        !wasCancelled || allowAfterCancel
}

/**
 * 哪些 [AgentEvent.RunNotice] 允许出现在状态行（纯函数，可单测）。
 *
 * 背景：状态行只该显示"正在做什么"，所以绝大多数内部 notice 一律不覆盖它
 * （历史真机反馈："已提醒模型评…"这种截断文案很违和）。
 * 但 2026-11-12 用户反馈"任务卡在一个地方一两个小时不动"——
 * 根因是模型静默重连的提示被无条件丢弃：单步最长 20 分钟，界面一个字都不变。
 * 这类**连接层**提示必须透出去，其它仍然丢弃。
 */
internal fun shouldSurfaceNotice(text: String): Boolean =
    text.contains("重连") || text.contains("无响应")
