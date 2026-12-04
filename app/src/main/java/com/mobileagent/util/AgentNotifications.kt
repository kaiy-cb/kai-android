package com.mobileagent.util

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import com.mobileagent.MainActivity
import com.mobileagent.R

/**
 * 任务提醒通知（参考主流 Agent 的「需要输入 / 需要审批 / 已完成」三类事件）。
 *
 * 手机相对桌面的最大优势就是这个：Agent 在后台跑任务，需要你确认或跑完了，
 * 通过通知把你叫回来，而不是让你盯着屏幕等。
 */
object AgentNotifications {

    private const val CHANNEL_ALERT = "agent_alert"
    const val ID_APPROVAL = 2001
    const val ID_QUESTION = 2002
    const val ID_DONE = 2003
    /** 横幅诊断通知（不自动消失，方便核对系统属性）。 */
    const val ID_DIAGNOSTIC = 2004
    /** 截图/读屏验证提示（提醒用户停在目标界面，别切回 KAI）。 */
    const val ID_VERIFY = 2005

    private fun ensureChannel(context: Context): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm != null && nm.getNotificationChannel(CHANNEL_ALERT) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ALERT,
                        "任务提醒",
                        NotificationManager.IMPORTANCE_HIGH,
                    ).apply {
                        description = "需要你确认、需要你回答、任务完成时的提醒"
                    },
                )
            }
        }
        return CHANNEL_ALERT
    }

    /**
     * 诊断用：发一条**不会被自动清掉**的通知，然后 dumpsys 就能看到系统给它的真实属性
     * （category / importance / flags），用来确认"能不能弹横幅"。
     */
    fun notifyDiagnostic(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val pi = openIntent(context)
        val builder = NotificationCompat.Builder(context, ensureChannel(context))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("🔔 横幅自检")
            .setContentText("看到这条在屏幕上弹出来 = 横幅正常；点它回到 App")
            .setStyle(NotificationCompat.BigTextStyle().bigText("看到这条在屏幕上弹出来 = 横幅正常；点它回到 App"))
            .makeHeadsUp(context, pi, ID_DIAGNOSTIC)
            .setAutoCancel(false) // 留在通知栏，方便 dumpsys 核对
        runCatching { nm.notify(ID_DIAGNOSTIC, builder.build()) }
    }

    private fun openIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK,
        ),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /**
     * 截图/读屏验证提示：
     * - active=true：Agent 正在目标 App 上取证，提醒用户**停在目标界面、不要切回 KAI**；
     * - active=false：验证结束，告诉用户**可以返回 KAI**。
     * 用同一个通知 id + setOnlyAlertOnce，避免连续截图时反复弹横幅打扰。
     */
    fun notifyVerification(context: Context, active: Boolean, targetLabel: String? = null) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val title = if (active) "📸 正在目标界面验证" else "✅ 验证完成，可以回 KAI"
        val body = if (active) {
            val target = targetLabel?.trim()?.takeIf { it.isNotBlank() } ?: "目标 App"
            "请停留在「$target」界面，暂时不要切回 KAI；验证完成后会再提示你。"
        } else {
            "不需要再看目标界面了，现在可以切回 KAI 了。"
        }
        val builder = NotificationCompat.Builder(context, ensureChannel(context))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setOngoing(active)
            .setAutoCancel(!active)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
        if (!active) {
            builder.setContentIntent(openIntent(context))
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                builder.setTimeoutAfter(8000L)
            }
        }
        runCatching { nm.notify("verify", ID_VERIFY, builder.build()) }
    }

    fun notifyApproval(context: Context, conversationId: Long?, requestId: Long, summary: String) =
        postGate(context, ID_APPROVAL, conversationId, requestId, "⚠️ 需要你的确认", summary)

    fun notifyQuestion(context: Context, conversationId: Long?, requestId: Long, question: String) =
        postGate(context, ID_QUESTION, conversationId, requestId, "💬 有一个问题等你选", question)

    fun cancelApproval(context: Context, conversationId: Long?) = cancelGate(context, ID_APPROVAL, conversationId)

    fun cancelQuestion(context: Context, conversationId: Long?) = cancelGate(context, ID_QUESTION, conversationId)

    private fun gateTag(conversationId: Long?): String = "gate:${conversationId ?: "unassigned"}"

    private fun cancelGate(context: Context, id: Int, conversationId: Long?) {
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(gateTag(conversationId), id)
        }
    }

    private fun postGate(
        context: Context,
        id: Int,
        conversationId: Long?,
        requestId: Long,
        title: String,
        text: String,
    ) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            // Extras do not distinguish PendingIntents. A data URI keeps simultaneous
            // requests and their target conversations from overwriting one another.
            data = Uri.parse("kai://gate/$id/${conversationId ?: "unassigned"}/$requestId")
            if (conversationId != null) putExtra(EXTRA_CONVERSATION_ID, conversationId)
        }
        val pi = PendingIntent.getActivity(
            context,
            id,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val safeText = text.trim().ifBlank { "（无内容）" }
        val notification = NotificationCompat.Builder(context, ensureChannel(context))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(safeText.take(120))
            .setStyle(NotificationCompat.BigTextStyle().bigText(safeText.take(400)))
            .makeHeadsUp(context, pi, id)
            .build()
        // Tag + id gives every conversation an independent approval/question slot.
        runCatching { nm.notify(gateTag(conversationId), id, notification) }
    }

    /** 通知里带的会话 id：点通知 → 直接切到那个对话（Codex 式"失焦完成提醒"）。 */
    const val EXTRA_CONVERSATION_ID = "conversation_id"

    /**
     * 任务完成通知：文案明确指向是哪个对话完成的，点击直达该会话。
     * 只有在用户没看着那个会话（或 App 在后台）时才推（见 RunNoticeViewModel）。
     */
    /**
     * 让通知**在屏幕上直接弹出来**（heads-up 横幅），而不是只躺在通知栏里。
     *
     * 为什么需要这几行（真机反馈："只有下拉状态栏才看得到，不够明显"）：
     * 光把频道设成 IMPORTANCE_HIGH **不保证**弹出横幅 —— Android 还要求这条通知
     * 带有"紧急"的语义标记。系统对**来电/闹钟**那套（category + fullScreenIntent）
     * 是明确会弹的，所以这里照那套来：
     * - `setCategory(CATEGORY_CALL)`：告诉系统这是需要立刻处理的事；
     * - 高优先级 + 声音 + 震动；
     * - `setFullScreenIntent`：**屏幕锁着时直接亮屏显示**（解锁状态下系统会退化成横幅）。
     *   Android 14+ 对全屏 intent 有限制，所以用 runCatching 包住：拿不到权限也不影响横幅。
     */
    private fun NotificationCompat.Builder.makeHeadsUp(
        context: Context,
        intent: PendingIntent,
        id: Int,
    ): NotificationCompat.Builder = apply {
        setPriority(NotificationCompat.PRIORITY_MAX)
        setCategory(NotificationCompat.CATEGORY_CALL)
        setDefaults(NotificationCompat.DEFAULT_ALL)
        setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        setWhen(System.currentTimeMillis())
        setShowWhen(true)
        setAutoCancel(true)
        setContentIntent(intent)
        runCatching { setFullScreenIntent(intent, true) }
    }

    /**
     * 「任务完成」通知按**会话 tag**隔离（F2-4，2026-11-04）。
     *
     * 原来所有完成通知共用固定 id [ID_DONE]：多会话在后台先后跑完时，
     * 后一条会把前一条**整个覆盖**（用户只看到最后一个完成）。改成 tag 后每个会话
     * 各占一条，互不覆盖；同一会话再次完成只更新自己那条。
     */
    internal fun doneTag(conversationId: Long?): String = "done:${conversationId ?: "unassigned"}"

    /** 清掉某个会话的「任务完成」通知（点通知进入会话 / 已查看时调用）。 */
    fun cancelDone(context: Context, conversationId: Long) {
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(doneTag(conversationId), ID_DONE)
        }
    }

    fun notifyDone(context: Context, conversationId: Long, conversationTitle: String, preview: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val name = conversationTitle.trim().ifBlank { "会话" }
        val text = buildString {
            append("对话「").append(name.take(24)).append("」的任务已完成")
            if (preview.isNotBlank()) append("：").append(preview.trim().take(120))
        }
        val intent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(EXTRA_CONVERSATION_ID, conversationId)
        }
        val pi = PendingIntent.getActivity(
            context,
            conversationId.toInt(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(context, ensureChannel(context))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("✅ 任务完成")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .makeHeadsUp(context, pi, ID_DONE)
        // 诊断：通知没出现时先看这里（权限/通道/异常三类原因分开记）。
        val result = runCatching { nm.notify(doneTag(conversationId), ID_DONE, builder.build()) }
        if (result.isFailure) {
            android.util.Log.w(
                "KAI_NOTICE",
                "notifyDone failed conv=$conversationId err=" + result.exceptionOrNull()?.message,
            )
        } else {
            val enabled = runCatching { nm.areNotificationsEnabled() }.getOrDefault(false)
            val channel = runCatching { nm.getNotificationChannel(CHANNEL_ALERT) }.getOrNull()
            android.util.Log.w(
                "KAI_NOTICE",
                "notifyDone ok conv=$conversationId enabled=$enabled channelImportance=${channel?.importance}",
            )
        }
    }

    fun notifyDone(context: Context, preview: String) =
        post(context, doneTag(null), ID_DONE, "✅ 任务完成", preview)

    fun cancel(context: Context, id: Int) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(id) }
    }

    private fun post(context: Context, tag: String, id: Int, title: String, text: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val safeText = text.trim().ifBlank { "（无内容）" }
        val builder = NotificationCompat.Builder(context, ensureChannel(context))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(safeText.take(120))
            .setStyle(NotificationCompat.BigTextStyle().bigText(safeText.take(400)))
        // 需要你确认 / 需要你回答 —— 同样要弹出来，不能只躺在通知栏
        builder.makeHeadsUp(context, openIntent(context), id)
        runCatching { nm.notify(tag, id, builder.build()) }
    }
}
