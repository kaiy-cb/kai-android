package com.mobileagent.agent

import javax.inject.Inject
import javax.inject.Singleton

/**
 * 系统入口 → 聊天输入框的一次性交接：用户在外面的 App 里**选中文字点「KAI」**
 * （ACTION_PROCESS_TEXT）或**分享文本到 KAI**（ACTION_SEND）时使用。
 *
 * 为什么需要它：系统入口（Activity intent）和聊天页（Compose + ChatViewModel）在
 * 不同生命周期里，拿不到同一个 ViewModel；用这个应用级小信箱垫一下：取走即清。
 *
 * 与 [SetupHandoff] 的区别：这是"外部 App → KAI"，那条是"开箱向导 → 聊天"；
 * 行为都是"把一段文本放进输入框，用户自己决定发不发"（不自动发送、不偷跑模型）。
 */
@Singleton
class ShareHandoff @Inject constructor() {

    private val lock = Any()
    private var pending: String? = null

    fun offer(text: String?) {
        val t = text?.trim().orEmpty()
        if (t.isEmpty()) return
        synchronized(lock) { pending = t.take(MAX_CHARS) }
    }

    /** 取走并清空；没有就返回 null。 */
    fun take(): String? = synchronized(lock) { pending.also { pending = null } }

    companion object {
        /** 分享进来的文本上限：太长的内容塞进输入框反而没法编辑。 */
        const val MAX_CHARS = 60_000
    }
}
