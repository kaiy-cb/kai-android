package com.mobileagent.agent

import javax.inject.Inject
import javax.inject.Singleton

/**
 * 「用户此刻正在看哪个会话」——运行层需要它来判断任务完成时要不要提醒：
 * - 完成时用户就在这个会话里 → 不弹横幅、不推通知（声音照旧）；
 * - 用户在看别处/App 在后台 → 记「完成未读」（蓝点）+ 提醒。
 *
 * 之所以单独抽出来，是因为 RunCoordinator 是应用级单例、不认识任何界面。
 */
@Singleton
class ViewingState @Inject constructor() {

    @Volatile
    var conversationId: Long? = null
        private set

    fun set(id: Long?) {
        conversationId = id
    }

    fun isViewing(id: Long): Boolean = conversationId == id
}
