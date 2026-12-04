package com.mobileagent.tools

import com.mobileagent.agent.AgentLevel
import java.util.concurrent.ConcurrentHashMap

/**
 * 当前会话**实际生效**的执行模式（自动档解析后的真实档：日常/开发/逆向），供工具层做能力门禁。
 *
 * 为什么需要它：
 * - 子代理是开发/逆向档的能力边界（免费，但日常档不开放，控制成本）；
 * - 只在"暴露工具时过滤"不够：模型仍可能通过 `use_tools` 或直接构造 tool call 声称/尝试调用子代理；
 * - 工具层需要知道本轮真实档位，才能拒绝并给出准确话术，而不是让模型"嘴硬说可以"。
 *
 * 由 AgentLoop 在任务开始时设置，任务结束清理。
 */
object AgentRunLevelHolder {

    private val levels = ConcurrentHashMap<Long, AgentLevel>()

    fun set(conversationId: Long?, level: AgentLevel) {
        val id = conversationId ?: return
        levels[id] = level
    }

    fun get(conversationId: Long?): AgentLevel? =
        conversationId?.let { levels[it] }

    fun clear(conversationId: Long?) {
        conversationId?.let { levels.remove(it) }
    }

    /** 子代理/草稿落盘是"开发/逆向"档的能力边界（AUTO 解析到这两档后同样可用）；**不是收费能力**。 */
    fun subagentAllowed(conversationId: Long?): Boolean =
        get(conversationId)?.let { it == AgentLevel.DEVELOP || it == AgentLevel.REVERSE } == true

    /** 给模型/用户的统一话术：为什么现在不能用、怎样才能用（收费已取消，只剩档位边界）。 */
    const val SUBAGENT_LOCKED_MESSAGE: String =
        "子代理是「开发」/「逆向」档的能力（自动档解析到这两档同样可用）。当前是「日常」档，" +
            "不开放子代理；需要并行调研/起草时，请把执行模式切到「开发」「逆向」或「自动」（能力免费）。"
}
