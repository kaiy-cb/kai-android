package com.mobileagent.util

import android.content.Context
import android.content.Intent
import com.mobileagent.MainActivity
import com.mobileagent.data.settings.SettingsRepository
import com.mobileagent.tools.ApprovalGate
import com.mobileagent.tools.QuestionGate
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Waiting requests remain observable when the chat destination is no longer on the back stack. */
@Singleton
class GateNotificationController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val approvalGate: ApprovalGate,
    private val questionGate: QuestionGate,
    private val settings: SettingsRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val started = AtomicBoolean(false)

    /**
     * 是否允许把 KAI 强行拉到前台（设置项，默认关）。
     *
     * 0.1.20 起默认 false：用户实测在横屏游戏里被"需要确认"突然拉走，体验很差。
     * 关闭时仍发高优先级通知 + 浮层显示「需要你确认」，但**不打断**当前 App；
     * 用户在设置里打开「审批/提问时自动切回 KAI」才恢复旧行为。
     */
    @Volatile
    private var autoReturn = false

    /** 自动回到 KAI：后台权限不足时会失败，通知仍是兜底。 */
    private fun bringToFrontIfBackground() {
        runCatching {
            context.startActivity(
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
    }

    private fun maybeBringToFront() {
        if (autoReturn && !AppForeground.isForeground) bringToFrontIfBackground()
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        AgentNotifications.cancel(context, AgentNotifications.ID_APPROVAL)
        AgentNotifications.cancel(context, AgentNotifications.ID_QUESTION)
        // 跟设置保持同步：用户可在设置里打开「自动切回」（默认关）
        scope.launch {
            settings.settings.collect { autoReturn = it.autoReturnOnGate }
        }
        scope.launch {
            var previous = emptyMap<Long?, ApprovalGate.Pending>()
            approvalGate.pendingByConversation.collect { current ->
                previous.keys.filter { it !in current }.forEach {
                    AgentNotifications.cancelApproval(context, it)
                }
                current.forEach { (conversationId, pending) ->
                    if (previous[conversationId]?.id != pending.id) {
                        AgentNotifications.notifyApproval(
                            context,
                            conversationId,
                            pending.id,
                            "${pending.reason}\n${pending.summary.take(150)}",
                        )
                        // 默认只提醒；设置里打开"自动切回"时才把 KAI 拉回前台
                        maybeBringToFront()
                    }
                }
                previous = current
            }
        }
        scope.launch {
            var previous = emptyMap<Long?, QuestionGate.Pending>()
            questionGate.pendingByConversation.collect { current ->
                previous.keys.filter { it !in current }.forEach {
                    AgentNotifications.cancelQuestion(context, it)
                }
                current.forEach { (conversationId, pending) ->
                    if (previous[conversationId]?.id != pending.id) {
                        AgentNotifications.notifyQuestion(context, conversationId, pending.id, pending.question)
                        maybeBringToFront()
                    }
                }
                previous = current
            }
        }
    }
}
