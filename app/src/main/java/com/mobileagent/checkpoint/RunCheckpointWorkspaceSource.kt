package com.mobileagent.checkpoint

import android.content.Context
import com.mobileagent.agent.workspace.CheckpointFileRef
import com.mobileagent.agent.workspace.WorkspaceCheckpointSource

/**
 * `WorkspaceCheckpointSource` 的真实实现：把 [RunCheckpointStore] 的本轮清单
 * 暴露给工作区变更追踪（非 git 回退用）。
 *
 * 为什么放在 checkpoint 包：依赖方向是 checkpoint → workspace（workspace 不知道检查点实现），
 * 由 AppModule 在 DI 层装配。
 *
 * 只认"本轮"：manifest 的开始时间必须不早于追踪器 begin 的时间（RunCoordinator 先 begin、
 * AgentLoop 随后 RunCheckpointStore.begin，所以正常情况 manifest 更晚）。
 */
class RunCheckpointWorkspaceSource(
    private val context: Context,
) : WorkspaceCheckpointSource {

    override fun latestRunFiles(conversationId: Long, runStartedAt: Long): List<CheckpointFileRef>? {
        val manifest = RunCheckpointStore.latest(context, conversationId) ?: return null
        // 上一轮残留的清单不是本轮 → 不冒充
        if (manifest.startedAt < runStartedAt) return null
        return manifest.entries.map { entry ->
            CheckpointFileRef(
                path = entry.path,
                backupPath = entry.backupPath,
                existedBefore = entry.existedBefore,
            )
        }
    }
}
