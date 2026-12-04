package com.mobileagent.agent

import javax.inject.Inject
import javax.inject.Singleton

/**
 * 开箱向导 → 聊天页的一次性交接。
 *
 * 场景：用户在向导的完成页点了一个示例任务，希望它出现在聊天输入框里。
 * 向导跑在 NavHost 之外、聊天在 NavHost 里，两边拿不到同一个 ChatViewModel，
 * 所以用这个应用级小信箱垫一下：取走即清，不落库、不留痕。
 */
@Singleton
class SetupHandoff @Inject constructor() {

    private val lock = Any()
    private var pending: String? = null

    fun offer(text: String) {
        if (text.isBlank()) return
        synchronized(lock) { pending = text }
    }

    /** 取走并清空；没有就返回 null。 */
    fun take(): String? = synchronized(lock) { pending.also { pending = null } }
}
