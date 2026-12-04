package com.mobileagent.agent

/**
 * 「能做什么」功能目录 → 聊天输入框的一次性交接（2026-11-02）。
 *
 * 用户在功能目录里点了某个示例任务：把示例文本放进输入框让他确认后再发送
 * （不自动发送、不偷跑模型）。与 [SetupHandoff]/[ShareHandoff] 同款"应用级小信箱"。
 */
object CapabilityHandoff {

    @Volatile
    private var pending: String? = null

    fun offer(text: String?) {
        val t = text?.trim().orEmpty()
        if (t.isEmpty()) return
        pending = t.take(MAX_CHARS)
    }

    /** 取走并清空；没有返回 null。 */
    fun take(): String? {
        val t = pending
        pending = null
        return t
    }

    private const val MAX_CHARS = 2_000
}
