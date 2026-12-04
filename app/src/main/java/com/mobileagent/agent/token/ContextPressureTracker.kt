package com.mobileagent.agent.token

import com.mobileagent.util.TokenEstimator

/**
 * 运行期上下文压力累计器（[TokenMeter] 的生产接线层）。
 *
 * 为什么需要这个类：`TokenMeter` 本身是纯函数，要求调用方给出"最近一次真实 usage"与
 * "自那之后净增的 token"。主循环里这两个事实天然分散——usage 在某一步的流式结果里，
 * 增长发生在之后每个助手消息/工具结果上。把"记住锚点 + 累计增量"收进一个可单测的小对象，
 * 主循环只留两三个单行调用，避免把状态机塞进已经贴 JVM 64KB 上限的 flow lambda。
 *
 * 语义与 DeepSeek Harness（MIT）的 token-meter 一致：
 * - [snapshot] 只是给界面看的**参考值**，不做计费依据、不做"能不能发下一条"的门禁；
 * - 压缩后旧的真实 usage 已不代表当前上下文（历史换成了摘要+尾窗），必须作废锚点
 *   （[onCompacted]），否则投影会永远停在压缩前的体积上（用户见过"压缩完还是 100%"）。
 *
 * 线程约束：**非线程安全**，只在 AgentLoop 的 flow 协程内单写者使用（DSH 同款单写者假设）。
 */
class ContextPressureTracker {

    /** 最近一次成功的提供方真实用量；null = 本轮还没有真值锚点（不瞎猜投影）。 */
    private var lastUsage: UsageSample? = null

    /** 自锚点之后上下文净增的启发式 token（新增消息为正；压缩作废时清零）。 */
    private var deltaSinceUsage: Int = 0

    /**
     * 收到一次真实的提供方 usage：锚点前移、增量清零。
     *
     * 为什么 completionTokens/cachedTokens 也要收：它们与 prompt 是同一次请求的观测，
     * 绑在一起记录，避免以后需要成本展示时再从别处拼一个不同时刻的值。
     */
    fun onUsage(promptTokens: Int, completionTokens: Int = 0, cachedTokens: Int = 0) {
        lastUsage = UsageSample(
            promptTokens = promptTokens.coerceAtLeast(0),
            completionTokens = completionTokens.coerceAtLeast(0),
            cachedTokens = cachedTokens.coerceAtLeast(0),
        )
        deltaSinceUsage = 0
    }

    /**
     * 累计一段**将要进入下一次请求**的新增文本（工具结果 / 助手正文 / 工具调用参数）。
     *
     * 为什么只算新增、不重估整段历史：真实 usage 是唯一真值，重估整段等于用启发式替换真值；
     * 而"自那之后新增了什么"是增量语义，天然覆盖"压缩后变少"（作废锚点）的情形（DSH 同款）。
     */
    fun addText(text: String?) {
        if (text.isNullOrEmpty()) return
        // 4 token/条的消息开销与 TokenMeter.estimateMessages 同口径（role 标记/分隔符）。
        addTokens(TokenEstimator.estimate(text).coerceAtLeast(0) + MESSAGE_OVERHEAD_TOKENS)
    }

    /** 累计一个已估算好的 token 增量（非负；负数没有语义，按 0 处理）。 */
    fun addTokens(tokens: Int) {
        if (tokens <= 0) return
        deltaSinceUsage = saturatingAdd(deltaSinceUsage, tokens)
    }

    /**
     * 压缩完成：历史已被摘要+尾窗替换，旧 usage 不再代表当前上下文。
     * 作废锚点后投影为 null，等下一次真实请求重新锚定（界面此时改用压缩后的估算，与圆环口径一致）。
     */
    fun onCompacted() {
        lastUsage = null
        deltaSinceUsage = 0
    }

    /** 生成当前的压力投影（null usage 时 pressure/projected 均为 null，窗口仍可单独给）。 */
    fun snapshot(contextWindow: Int?): ContextPressure =
        TokenMeter.contextPressure(lastUsage, deltaSinceUsage, contextWindow)

    /** 诊断/测试：锚点之后的累计增量（token）。 */
    fun deltaTokens(): Int = deltaSinceUsage

    /** 诊断/测试：是否已有真值锚点。 */
    fun hasAnchor(): Boolean = lastUsage != null

    private fun saturatingAdd(base: Int, add: Int): Int {
        val sum = base.toLong() + add.toLong()
        return sum.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }

    private companion object {
        /** 与 TokenMeter.estimateMessages 的单条消息开销保持一致。 */
        const val MESSAGE_OVERHEAD_TOKENS = 4
    }
}
