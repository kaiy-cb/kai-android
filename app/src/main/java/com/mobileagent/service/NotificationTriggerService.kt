package com.mobileagent.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.mobileagent.agent.NotificationTrigger
import com.mobileagent.agent.RunCoordinator
import com.mobileagent.data.repo.ConversationRepository
import dagger.hilt.android.AndroidEntryPoint
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 通知触发任务（P2-10）：指定 App 的通知到达时，按 `files/triggers/notifications.txt`
 * 的规则把一段指令投递到目标会话执行——手机 Agent 相对桌面端最不可替代的能力。
 *
 * 需要用户开启「通知使用权」（设置 → 权限与引导 有入口）。没开启时这个服务不被系统绑定，
 * 一切照常，不会有任何报错。
 *
 * 防风暴：规则级冷却 + 内容去重（见 [NotificationTrigger.Cooldown]），
 * 每条投递都写审计账（谁触发的、投到哪、发了什么指令）。
 */
@AndroidEntryPoint
class NotificationTriggerService : NotificationListenerService() {

    @Inject
    lateinit var runCoordinator: RunCoordinator

    @Inject
    lateinit var conversations: ConversationRepository

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val router: NotificationTriggerRouter by lazy {
        NotificationTriggerRouter(
            filesDir = filesDir,
            // 审计 SEC-04：投递边界统一包一层「自动触发·不可信外部数据」。
            // 通知正文来自任何 App（含网页通知/垃圾短信），不能因为"用户配过规则"就当成指令；
            // 路由层还会对正文逐段标注，这里是任务级的第二道标记（来源不是用户本人）。
            // R2-P1（SEC-04 最小加固）：
            // - 高风险指令粗筛：命中直接拒绝投递（外部通知不能驱动转账/删除/下载执行）；
            // - 通过后标记"本会话处于自动触发窗口" → ToolRegistry.riskGate 强制非 LOW 工具弹审批；
            // - `on *` 规则在 prompt 里追加显著提示（规则命中任意 App 属于高危自动执行面）。
            send = { conversationId, prompt ->
                val risk = NotificationTrigger.autoRunRisk(prompt)
                if (risk != null) {
                    runCatching {
                        com.mobileagent.util.AuditLog.record(
                            context = this@NotificationTriggerService,
                            toolName = "notification_trigger_refused",
                            argumentsJson = "{\"conversationId\":" + conversationId + "}",
                            ok = false,
                            resultPreview = risk,
                            elapsedMs = 0L,
                        )
                    }
                    Log.w(TAG, "auto trigger refused: $risk")
                } else {
                    NotificationTrigger.markTriggered(conversationId)
                    val wildcardNote = if (wildcardRuleConfigured()) {
                        "\n（注意：当前通知触发规则包含 `on *`，任意 App 的通知都可能触发本任务）"
                    } else {
                        ""
                    }
                    runCoordinator.send(
                        conversationId,
                        NotificationTrigger.guardPrompt(prompt + wildcardNote),
                    )
                }
            },
            conversationExists = { id ->
                runCatching { conversations.getConversation(id) != null }.getOrDefault(false)
            },
        )
    }

    override fun onListenerConnected() {
        connected = true
        Log.i(TAG, "notification listener connected")
    }

    override fun onListenerDisconnected() {
        connected = false
        Log.i(TAG, "notification listener disconnected")
    }

    override fun onDestroy() {
        connected = false
        scope.cancel()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        // 自己的通知（审批/完成提醒）不许触发任务——否则会自环
        if (pkg == packageName) return
        // 没配规则就快速跳过：手机上每条通知都会走到这里，不做无意义的读取
        if (!runCatching { router.hasRules() }.getOrDefault(false)) return
        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            .ifBlank { extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString().orEmpty() }
        scope.launch {
            runCatching {
                val trace = router.route(pkg, title, text, notificationKey = sbn.key.orEmpty())
                lastTrace = trace
                appendDebugTrace(trace)
                if (trace.contains("FIRE ")) {
                    runCatching {
                        com.mobileagent.util.AuditLog.record(
                            context = this@NotificationTriggerService,
                            toolName = "notification_trigger",
                            argumentsJson = "{\"pkg\":\"$pkg\"}",
                            ok = true,
                            resultPreview = trace,
                            elapsedMs = 0L,
                        )
                    }
                }
            }.onFailure { Log.w(TAG, "route failed: ${it.message}") }
        }
    }

    /** 当前 triggers 规则里是否有 `on *`（任意 App 通知都能触发）——用于投递前的显著提示。 */
    private fun wildcardRuleConfigured(): Boolean = runCatching {
        val file = NotificationTrigger.rulesFile(filesDir)
        if (!file.isFile) return@runCatching false
        NotificationTrigger.hasWildcardRule(NotificationTrigger.parse(file.readText()).rules)
    }.getOrDefault(false)

    private fun appendDebugTrace(trace: String) {
        if (!com.mobileagent.BuildConfig.DEBUG) return
        runCatching {
            val dir = getExternalFilesDir(null) ?: return
            val f = File(dir, "debug_trigger.txt")
            if (f.exists() && f.length() > 20_000) f.delete()
            val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
            f.appendText("$t $trace\n")
        }
    }

    companion object {
        private const val TAG = "KaiTrigger"

        /** 通知使用权是否已连接（设置页/调试展示用）。 */
        @Volatile
        var connected: Boolean = false
            private set

        /** 最近一次决策轨迹（debug 展示）。 */
        @Volatile
        var lastTrace: String? = null
            private set
    }
}
