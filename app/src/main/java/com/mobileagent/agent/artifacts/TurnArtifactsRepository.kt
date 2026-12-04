package com.mobileagent.agent.artifacts

import com.mobileagent.agent.workspace.WorkspaceChangedFile
import com.mobileagent.agent.workspace.WorkspaceChanges
import com.mobileagent.agent.workspace.WorkspaceChangesSummary
import com.mobileagent.data.sessionlog.SessionEventRecorder
import com.mobileagent.tools.DeliverablesStore
import com.mobileagent.tools.PresentedFile
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 轮末「交付/改动」卡片的**唯一读取路径**（P0.3）。
 *
 * 为什么要有这一层（S11「共享会话派生数据只走一条读取路径」）：
 * UI 需要的数据来自三处——内存里的工作区摘要、内存里的交付清单、会话事件日志。
 * 如果让 ViewModel/界面自己拼（这次先读 store、那次先读事件），迟早出现两个来源的数据
 * 在同一条消息流里打架（本仓库已有 `state.items` 与 `displayItems` 混用导致闪屏的先例）。
 * 所以：**界面只调 [latest]，不直接碰事件文件、也不自己组装**。
 *
 * 读取顺序（内存优先）：
 * 1. [WorkspaceChanges.latest] + [DeliverablesStore.list]——本轮刚结束、记录器还在异步落盘时，
 *    只有内存里是立刻可用的；这是"轮末马上看到卡片"的关键；
 * 2. 两者都空 → 读会话事件日志里最近一条 `turn_artifacts`——App 重启/换进程后，
 *    内存是空的，但上一轮的产物已经作为事件落盘，卡片仍然可见。
 *
 * 写侧不在这里：RunCoordinator 收尾时写内存 store + 事件（一次事实，两处呈现）。
 */
@Singleton
class TurnArtifactsRepository @Inject constructor(
    private val sessionEvents: SessionEventRecorder,
) {

    /**
     * 当前会话最近一轮的产物（null = 没有可展示的；或读取失败——旁路失败不打扰界面）。
     *
     * 任何异常都吞掉返回 null：卡片是锦上添花，绝不能因为日志文件损坏/IO 失败拖垮聊天页。
     * 取消异常例外：照常抛出，让调用方的协程正确结束（S11：dispose/取消不能被吞）。
     */
    suspend fun latest(conversationId: Long): TurnArtifacts? = withContext(Dispatchers.IO) {
        try {
            val summary = WorkspaceChanges.latest(conversationId)
            val presented = DeliverablesStore.list(conversationId)
            if (summary != null || presented.isNotEmpty()) {
                return@withContext fromMemory(summary, presented)
            }
            // 内存里什么都没有：可能是进程重启（上一轮只留在事件里），也可能是本轮确实没产物。
            // 先把记录器队列排空（屏障，不是延时）：收尾是"入队即返回"的异步写入，
            // 轮末立刻来读时队尾可能还没落盘；不排空会把"本轮没产物"读成上一轮的旧事件，
            // 反而显示已经过期的卡片。flush 失败（日志被禁用等）不影响读取已落盘的内容。
            runCatching { sessionEvents.flush() }
            TurnArtifactsCodec.latest(sessionEvents.readEvents(conversationId))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            null
        }
    }

    /** 内存 store → 卡片模型（两块内存数据在同一时刻取出，避免读到"半轮"的新旧混合）。 */
    private fun fromMemory(
        summary: WorkspaceChangesSummary?,
        presented: List<PresentedFile>,
    ): TurnArtifacts = TurnArtifacts(
        turn = summary?.turn,
        cwd = summary?.cwd,
        files = summary?.files.orEmpty().map { it.toArtifactFile() },
        total = summary?.total ?: 0,
        added = summary?.added ?: 0L,
        deleted = summary?.deleted ?: 0L,
        presented = presented.map { TurnPresentedFile(it.path, it.description) },
    )
}

private fun WorkspaceChangedFile.toArtifactFile(): TurnArtifactFile = TurnArtifactFile(
    path = path,
    display = display,
    added = added,
    deleted = deleted,
    binary = binary,
    oversized = oversized,
)
