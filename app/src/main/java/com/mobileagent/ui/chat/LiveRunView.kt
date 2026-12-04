package com.mobileagent.ui.chat

import com.mobileagent.data.db.MessageEntity
import com.mobileagent.data.db.MessageRole
import com.mobileagent.data.db.MessageRow

/**
 * 实时视图相关的纯计算（与 Compose / Android 无关，可单测）。
 */

/**
 * 冻结前缀条数：本轮运行开始时已经落库的消息条数。
 *
 * 消息列表渲染成「冻结前缀 + 实时步骤」：前缀是本次运行之前的历史，
 * 实时步骤是尚未落库的当前输出。旧实现直接写 `take(startCount)`，
 * 一旦 startCount 因为切会话被重置为 0（实时状态与消息列表不同步），
 * 整段历史就会被 take(0) 吃光——用户看到的就是"往上滑什么都看不到、上下文丢失"。
 *
 * 这里的兜底：startCount 非法（<=0）时退化为"全部消息可见"。
 * 宁可让当前步短暂重复显示，也绝不丢历史。
 */
/**
 * 任务运行期间应该渲染哪些已落库消息：
 * 冻结前缀（避免实时区重复渲染已完成步骤）**加上**前缀之外新落库的用户/提示类消息。
 *
 * 为什么必须加上后半段：引导、排队续发是在任务运行中插入的用户消息，
 * 它们不在冻结前缀里；只画 take(startCount) 的话用户会看不到自己刚发的话，
 * 以为消息丢了、要等任务结束才出现（真实踩过的坑）。
 */
/**
 * 任务运行期间应该渲染哪些已落库消息：
 * 冻结前缀（避免实时区重复渲染已完成步骤）**加上**前缀之外新落库的用户/提示类消息。
 *
 * 为什么必须加上后半段：引导、排队续发是在任务运行中插入的用户消息，
 * 它们不在冻结前缀里；只画 take(startCount) 的话用户会看不到自己刚发的话，
 * 以为消息丢了、要等任务结束才出现（真实踩过的坑）。
 *
 * 保留 [MessageEntity] 版本（现有单测/上下文场景用），聊天页用轻量投影版本 [visibleDuringRunRows]。
 */
internal fun visibleDuringRun(
    messages: List<MessageEntity>,
    startCount: Int?,
): List<MessageEntity> = visibleDuringRunOf(messages, startCount) { it.role }

/** 聊天页版（P0-8）：MessageRow 轻量投影，不读 thinking 正文。 */
internal fun visibleDuringRunRows(
    messages: List<MessageRow>,
    startCount: Int?,
): List<MessageRow> = visibleDuringRunOf(messages, startCount) { it.role }

private inline fun <T> visibleDuringRunOf(
    messages: List<T>,
    startCount: Int?,
    roleOf: (T) -> String,
): List<T> {
    val limit = frozenPrefixCount(startCount, messages.size)
    val tail = messages.drop(limit).filter {
        val role = roleOf(it)
        role == MessageRole.USER ||
            role == MessageRole.NOTICE ||
            role == MessageRole.ERROR
    }
    return messages.take(limit) + tail
}

internal fun frozenPrefixCount(startCount: Int?, total: Int): Int {
    if (total <= 0) return 0
    val s = startCount ?: return total
    if (s <= 0) return total
    return s.coerceAtMost(total)
}

/** 会话切换时要恢复的滚动锚点：按消息 key 定位，而不是按像素/下标（下标会随消息增删漂移）。 */
data class ScrollAnchor(val itemKey: String, val offset: Int)

/**
 * 在当前的 key 序列里定位锚点。
 * 找不到（消息被编辑重发删掉等）返回 null，调用方退化为贴底。
 */
internal fun resolveAnchorIndex(keys: List<String>, anchor: ScrollAnchor?): Int? {
    if (anchor == null) return null
    val index = keys.indexOf(anchor.itemKey)
    return if (index >= 0) index else null
}

/**
 * 思考卡是否应该显示"正在思考…"：
 * 只有实时步骤仍处于**纯思考阶段**（还没有正文、也还没开始调用工具）时才显示。
 *
 * 用户反馈"思考完的内容仍然显示正在思考"的根因：旧条件只看"任务在跑 + 正文为空"，
 * 于是工具执行阶段（思考早已结束）还挂着"正在思考…"。工具一开始跑，思考就该收成摘要。
 */
internal fun isThinkingStreaming(live: Boolean, running: Boolean, text: String, toolCount: Int): Boolean =
    live && running && text.isBlank() && toolCount == 0

/**
 * 底部"正在思考"等待指示器的显示条件：还什么都没出来（没有思考流、没有工具卡）。
 * 工具已经跑起来还显示"正在思考"，就是用户反馈的状态失真。
 */
internal fun isWaitingFirstToken(live: Boolean, running: Boolean, thinking: String?, toolCount: Int): Boolean =
    live && running && thinking.isNullOrBlank() && toolCount == 0

/** 刚发送的用户消息才播放入场动画：历史消息、切换会话都不重播。 */
internal fun shouldAnimateUserMessage(
    createdAt: Long,
    isLast: Boolean,
    now: Long = System.currentTimeMillis(),
    windowMs: Long = 2_500L,
): Boolean = isLast && createdAt > 0 && now >= createdAt && now - createdAt <= windowMs

/** 超过一个工具调用才合并成"调用组"；单个调用保持原来的单卡。 */
internal fun shouldGroupToolCards(count: Int): Boolean = count > 1

/** 工具调用组的统计：总数 / 真失败 / 被策略拦截 / 需用户决定（三者语义不同，不能混算）。 */
internal data class ToolGroupStats(
    val total: Int,
    val failed: Int,
    val blocked: Int,
    val pending: Int = 0,
) {
    /** 需要用户关注的总数（失败 + 拦截 + 待定）。 */
    val attention: Int get() = failed + blocked + pending
}

internal fun toolGroupStats(tools: List<com.mobileagent.agent.ToolCard>): ToolGroupStats {
    var failed = 0
    var blocked = 0
    var pending = 0
    tools.forEach { card ->
        when (toolVisualStatus(card)) {
            ToolVisualStatus.FAILED -> failed++
            ToolVisualStatus.BLOCKED -> blocked++
            ToolVisualStatus.NEEDS_USER -> pending++
            else -> Unit
        }
    }
    return ToolGroupStats(tools.size, failed, blocked, pending)
}

/**
 * "只看失败"筛选：**只保留真失败/被拦截/需用户决定**。
 * 旧实现用 `!= OK` 会把 RUNNING、WARN（退出码非 0）也留下，按钮名不副实（审计 P2-2）。
 */
internal fun toolsNeedingAttention(
    tools: List<com.mobileagent.agent.ToolCard>,
): List<com.mobileagent.agent.ToolCard> = tools.filter {
    when (toolVisualStatus(it)) {
        ToolVisualStatus.FAILED, ToolVisualStatus.BLOCKED, ToolVisualStatus.NEEDS_USER -> true
        ToolVisualStatus.RUNNING, ToolVisualStatus.WARN, ToolVisualStatus.OK -> false
    }
}

/**
 * 调用组标题：工具与技能分开点出数量，用户一眼知道这组干了什么。
 * 有失败/拦截/待定时追加「失败 X · 拦截 Y · 待定 Z」——"拦截"与"待你决定"分开，避免数字骗人。
 */
internal fun toolGroupTitle(tools: List<com.mobileagent.agent.ToolCard>): String {
    val skills = tools.count { it.name == "use_skill" }
    val base = if (skills > 0) {
        "工具/技能调用 ${tools.size} 次（技能 $skills 次）"
    } else {
        "工具调用 ${tools.size} 次"
    }
    val stats = toolGroupStats(tools)
    val extras = buildList {
        if (stats.failed > 0) add("失败 ${stats.failed}")
        if (stats.blocked > 0) add("拦截 ${stats.blocked}")
        if (stats.pending > 0) add("待定 ${stats.pending}")
    }
    return if (extras.isEmpty()) base else "$base · ${extras.joinToString(" · ")}"
}
