package com.mobileagent.agent

/**
 * 「看屏幕」一次性交接：透明捕获 Activity 截完图 → 主界面建会话 → 聊天页取走截图并发出去。
 *
 * 为什么用系统助手入口（ACTION_ASSIST）：第三方 App 不允许在别的 App 前台时
 * 随意抓屏并唤起自己。设成系统"数字助手"后，系统会在**原界面之上**启动我们的
 * 透明 Activity，此时截图拿到的仍是用户看到的那个 App（而不是 KAI 自己）。
 *
 * 诚实边界：这条链路依赖用户把 KAI 设为默认助手（部分厂商 ROM 可能不允许改），
 * 且透明 Activity 的启动时机受系统调度影响；我们只做"能拿到就工作，拿不到就明确失败"。
 */
object LookScreenHandoff {

    @Volatile
    private var pendingShot: String? = null

    fun set(shotPath: String?) {
        if (shotPath.isNullOrBlank()) return
        pendingShot = shotPath
    }

    /** 取走并清空；没有返回 null。 */
    fun take(): String? {
        val path = pendingShot
        pendingShot = null
        return path
    }
}
