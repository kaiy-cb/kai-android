package com.mobileagent.agent

import com.mobileagent.data.repo.FileAttachment
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 运行中的「引导」队列（对齐 Codex 的 steering）：
 *
 * 用户在任务跑着的时候插一句话，**不打断**当前步骤；等这一步（含正在跑的工具）结束后，
 * 由 [AgentLoop] 在进入下一步之前取走、写进会话，模型下一步就能看到并顺着改道继续。
 *
 * 与「立即」的区别：
 * - 引导 = 插进当前任务，任务继续（步数、待办、上下文都不重置）；
 * - 立即 = 打断当前任务，把消息作为新的一轮重开。
 *
 * 单独一个单例（而不是挂在 RunCoordinator 上）是为了避免 RunCoordinator 与 AgentLoop 循环依赖。
 */
@Singleton
class GuidanceQueue @Inject constructor() {

    data class Pending(
        val text: String,
        val images: List<String>,
        val files: List<FileAttachment>,
        /** true = 消息已写进会话；未保存的引导由活动任务在下一步接收时落库。 */
        val saved: Boolean = false,
        /** Durable queue transfer, run only at an AgentLoop step boundary. */
        val persist: (suspend () -> Unit)? = null,
    )

    private val lock = Any()
    private val items = HashMap<Long, MutableList<Pending>>()

    /** 用户点「引导」：挂到该会话的待插入列表（任务结束后还没被取走也算数，见 RunCoordinator）。 */
    fun offer(
        conversationId: Long,
        text: String,
        images: List<String>,
        files: List<FileAttachment>,
        saved: Boolean = false,
        persist: (suspend () -> Unit)? = null,
    ) = synchronized(lock) {
        // Lookup and append must be atomic with drain/remove, otherwise an offer can
        // append to a detached list after drain has already taken its snapshot.
        items.getOrPut(conversationId) { mutableListOf() }
            .add(Pending(text, images, files, saved, persist))
        Unit
    }

    /** 取走并清空（AgentLoop 每进入新的一步前调用一次）。 */
    fun drain(conversationId: Long): List<Pending> = synchronized(lock) {
        items.remove(conversationId)?.toList().orEmpty()
    }

    /** 有挂着没取走的引导？ */
    fun hasPending(conversationId: Long): Boolean = synchronized(lock) {
        items[conversationId]?.isNotEmpty() == true
    }

    /** 会话被删除时清掉；普通停止会将未消费的引导放回可见队列。 */
    fun clear(conversationId: Long) = synchronized(lock) {
        items.remove(conversationId)
        Unit
    }

    companion object {
        /** 运行中「方向不对」纠正的统一前缀：消息会落库，用户/模型都能看出这是改道指令。 */
        const val CORRECTION_PREFIX = "【方向纠正】"

        fun formatCorrection(text: String): String {
            val t = text.trim()
            return if (t.startsWith(CORRECTION_PREFIX)) t else CORRECTION_PREFIX + t
        }

        /**
         * 引导消息进入模型上下文时附带的提醒（合并进用户消息，不新增一条消息、不破坏角色交替）：
         * 用户运行中补充的新要求**可能改变计划**——模型必须先判断再执行，
         * 而不是对新增要求视而不见、按旧计划闷头跑完（用户明确提过这个问题）。
         */
        const val REPLAN_HINT = "\n\n（系统提醒：这是我刚补充的新要求——先判断它是否改变当前计划：" +
            "改变就用 todo_write 更新待办清单并一句话说明调整；不改变就继续执行，别按旧计划闷头跑完。）"
    }
}
