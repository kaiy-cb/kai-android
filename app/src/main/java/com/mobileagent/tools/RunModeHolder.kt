package com.mobileagent.tools

import com.mobileagent.agent.ChatMode
import java.util.concurrent.ConcurrentHashMap

/**
 * 当前会话**本轮生效的工作模式**（默认 / 计划 / 目标），供工具层做硬门禁。
 *
 * 为什么需要它（2026-11-02 用户真机实测）：
 * - 「计划模式」的承诺是"先只读探索给计划、确认后才执行、不修改任何东西"，
 *   但实测模型第一件事就是 write_file——因为模式只是提示词里一行标签，工具层完全不知道；
 * - 光靠提示词拦不住弱模型（项目铁律 R11），所以把门禁写进 [ToolRegistry.execute] 的唯一收口。
 *
 * 由 AgentLoop 在每轮任务开始时写入（本轮模式冻结），任务结束清理。
 * 用户运行中切换模式只影响**下一轮**（与执行档位同一语义）。
 */
object RunModeHolder {

    private val modes = ConcurrentHashMap<Long, ChatMode>()

    /**
     * 计划模式下用户已确认执行（点确认卡 / 回答 ask_user 的"按此计划执行"）。
     * 确认后本轮剩余步骤按执行模式放行写操作；新一轮开始会重置（AgentLoop 写入模式时清掉）。
     */
    private val planConfirmed = ConcurrentHashMap<Long, Boolean>()

    fun set(conversationId: Long?, mode: ChatMode) {
        val id = conversationId ?: return
        modes[id] = mode
        // 新一轮：确认状态从 false 开始（同一轮内用户点确认后才放行）
        planConfirmed.remove(id)
    }

    fun get(conversationId: Long?): ChatMode =
        conversationId?.let { modes[it] } ?: ChatMode.DEFAULT

    /** 用户在计划模式里确认了计划：本轮剩余步骤按执行模式放行。 */
    fun markPlanConfirmed(conversationId: Long?) {
        conversationId?.let { planConfirmed[it] = true }
    }

    fun planConfirmed(conversationId: Long?): Boolean =
        conversationId?.let { planConfirmed[it] == true } ?: false

    fun clear(conversationId: Long?) {
        conversationId?.let {
            modes.remove(it)
            planConfirmed.remove(it)
        }
    }
}
