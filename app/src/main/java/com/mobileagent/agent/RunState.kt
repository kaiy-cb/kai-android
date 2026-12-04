package com.mobileagent.agent

import com.mobileagent.data.repo.FileAttachment

/**
 * 运行期状态模型（从 ChatViewModel 抽出来，交给应用级的 RunCoordinator 持有）：
 * 这些类型描述的是「某个会话正在跑什么」，与任何界面页面无关。
 */

enum class ToolStatus { RUNNING, OK, FAILED }

data class ToolCard(
    val key: String,
    val name: String,
    val args: String,
    val status: ToolStatus,
    val output: String?,
    val elapsedMs: Long?,
)

/** 一次 step 的实时内容（尚未落库的当前输出）。 */
data class LiveStep(
    val step: Int,
    val text: String,
    val thinking: String = "",
    val tools: List<ToolCard> = emptyList(),
)

/** 某会话正在进行的实时视图：startCount = 本轮开始前已落库的消息条数（冻结前缀）。 */
data class LiveRunState(
    val startCount: Int,
    val steps: List<LiveStep>,
)

/** 运行中排队的一条消息（文本 + 图片/文件附件）。 */
data class QueuedMessage(
    val text: String,
    val images: List<String> = emptyList(),
    val files: List<FileAttachment> = emptyList(),
) {
    val preview: String
        get() = text.ifBlank {
            when {
                images.isNotEmpty() -> "[图片]"
                files.isNotEmpty() -> "[文件]"
                else -> ""
            }
        }
}

/** 某会话的运行快照（界面唯一数据源，按会话隔离）。 */
data class ConversationRunState(
    val conversationId: Long,
    val running: Boolean = false,
    val cancelling: Boolean = false,
    val startAt: Long = 0L,
    val status: String = "准备中…",
    val todos: List<TodoItem> = emptyList(),
    /**
     * 计划模式产出的计划（非空 = 等用户确认「开始执行」）。
     * 2026-11-02 计划/目标模式改造：UI 在输入框上方显示确认条。
     */
    val planReadyGoal: String = "",
    val planReadySteps: List<String> = emptyList(),
    val queued: List<QueuedMessage> = emptyList(),
    val live: LiveRunState? = null,
    /** 最近一次请求的上下文用量（顶栏/用量环用） */
    val promptTokens: Int? = null,
    val cachedTokens: Int? = null,
    /**
     * 预计**下一次**请求的 prompt 体积（TokenMeter 投影，参考值）。
     * null = 本轮还没有真实 usage 锚点（或刚压缩完，等下一次真实请求重新锚定）。
     * 只用于界面展示，不参与压缩/发送判断（门禁见 ContextBudget）。
     */
    val projectedTokens: Int? = null,
    val contextWindow: Int = 0,
    val compacting: Boolean = false,
    /**
     * 本轮执行深度的实际解析结果（自动档=最终选中的档；中途升档会更新）。
     * null = 还没收到解析事件（刚起跑）或不是本轮数据。
     */
    val agentLevel: AgentLevelRuntime? = null,
    /** 上一次任务失败的原因（成功/取消时为 null）：任务看板据此给「重试」。 */
    val lastRunError: String? = null,
    /**
     * 上一轮「没真正完成」的提示（2026-11-10）。非空 = 计划/待办未收口或缺强验收；
     * 聊天里另有一条持久 NOTICE（老客户端也能看到），这里供界面常驻显示。
     */
    val lastRunIncomplete: String? = null,
    /**
     * 上一轮是否是「用户主动停止」。仅用于界面上把活动头从「已完成」改成「已停止」，
     * 避免用户停止任务后看到"已完成"以为已经做完了（2026-11-08 发布前验收修复）。
     */
    val lastRunStopped: Boolean = false,
)

/** 一个会话的任务结束（成功或失败）时广播，供通知/横幅/蓝点使用。 */
data class RunCompletion(
    val conversationId: Long,
    val title: String,
    val preview: String,
    /** 结束时用户是否正停留在该会话（是则界面已在眼前，不再打扰） */
    val viewed: Boolean,
)

/** 「编辑排队消息」→ 整条（含附件）回填输入框。 */
data class QueueItemRestored(val item: QueuedMessage)
