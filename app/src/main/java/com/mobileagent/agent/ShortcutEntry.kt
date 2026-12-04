package com.mobileagent.agent

/**
 * 桌面长按图标快捷方式的交接（static shortcuts → App）。
 *
 * 为什么需要：手机上最顺手的"系统入口"其实是**长按 App 图标**——
 * 不用先打开 KAI、不用找按钮。这里承接三个入口：
 * - 新对话：直接建话题进聊天；
 * - 语音提问：建话题 + 自动开始语音输入（录音权限/模型缺失时由现有流程提示）；
 * - 任务看板：直接打开看板（配合 [com.mobileagent.ui.nav.PendingTasksNavigation] 导航）。
 *
 * 语音是"一次性信号"：页面打开后由 ChatViewModel 取走并触发一次录音，取走即清。
 */
object ShortcutEntry {

    @Volatile
    private var voicePending = false

    fun requestVoice() {
        voicePending = true
    }

    /** 取走语音请求；没有返回 false。 */
    fun consumeVoice(): Boolean {
        val pending = voicePending
        voicePending = false
        return pending
    }
}
