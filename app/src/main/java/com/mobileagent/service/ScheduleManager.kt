package com.mobileagent.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.mobileagent.agent.ScheduledTask
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 定时任务的排程层（P2-11）：读 `files/triggers/schedules.txt`，把每条任务排成 AlarmManager 闹钟。
 *
 * 排程是**幂等**的：同一行每次重排都用同一 requestCode + FLAG_UPDATE_CURRENT 覆盖旧闹钟，
 * 所以「App 启动时」「每次任务跑完后」「debug 手动」都可以放心重排，不会重复触发。
 * 行被用户删掉 = 取消：闹钟到点前 [TaskAlarmReceiver] 会核对行还在不在。
 */
@Singleton
class ScheduleManager @Inject constructor(
    @ApplicationContext private val context: Context,
    /** 任务错过时在对应会话里留一条提示（用户能看见"为什么没执行"），并写 missed.log。 */
    private val conversations: com.mobileagent.data.repo.ConversationRepository,
) {

    companion object {
        const val EXTRA_CONVERSATION_ID = "conversationId"
        const val EXTRA_INSTRUCTION = "instruction"
        const val EXTRA_RAW = "raw"

        /**
         * 重复任务"过点太久"的补跑标记：true 时接收端跑完只补最近一次，再推进到未来时点
         * （DSH 的 latest-only 追赶语义），不会连续补跑一堆历史时点。
         */
        const val EXTRA_CATCH_UP = "catchUp"

        /** 最近一次排程轨迹（debug 展示）。 */
        @Volatile
        var lastReport: String? = null
            private set
    }

    /** 读文件 → 排闹钟（未来的 + 刚到点的立即补触发）；过点太久的移除。返回轨迹。 */
    suspend fun reschedule(): String = withContext(Dispatchers.IO) {
        val file = ScheduledTask.file(context.filesDir)
        if (!file.isFile) {
            val report = "no schedule file: ${file.absolutePath}"
            lastReport = report
            return@withContext report
        }
        val text = runCatching { file.readText() }.getOrDefault("")
        val parsed = ScheduledTask.parse(text)
        val now = System.currentTimeMillis()
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val sb = StringBuilder()
        sb.appendLine("tasks=${parsed.tasks.size} bad=${parsed.badLines.size} exact=${canExact()}")
        parsed.badLines.forEach { sb.appendLine("bad: $it") }
        var working = text
        val missed = ArrayList<ScheduledTask.Task>()
        for (task in parsed.tasks) {
            if (ScheduledTask.isTooOld(task, now)) {
                if (task.isRecurring) {
                    // P1.3 步3：重复任务过点太久 → 只补跑最近一次（立即排一次），跑完由接收端推进到未来时点。
                    // 旧实现直接删行，会让"每天 9 点"在手机重启一次后永久消失——这是重复任务与一次性任务的关键区别。
                    val triggerAt = now + 2_000L
                    if (am != null) {
                        arm(am, task, triggerAt, catchUp = true)
                        sb.appendLine("ARMED(catch-up) at=${ScheduledTask.format(triggerAt)} ${task.raw}")
                    } else {
                        sb.appendLine("NO_ALARM_SERVICE ${task.raw}")
                    }
                    continue
                }
                working = ScheduledTask.removeLine(working, task.raw)
                missed.add(task)
                sb.appendLine("REMOVED(overdue) ${task.raw}")
                continue
            }
            // 刚到点（容忍窗口内、进程之前没跑）→ 立即触发一次；未来 → 到点触发
            val triggerAt = maxOf(task.atMillis, now + 2_000L)
            if (am != null) {
                arm(am, task, triggerAt, catchUp = false)
                sb.appendLine("ARMED at=${ScheduledTask.format(triggerAt)} ${task.raw}")
            } else {
                sb.appendLine("NO_ALARM_SERVICE ${task.raw}")
            }
        }
        if (working != text) runCatching { file.writeText(working) }
        if (missed.isNotEmpty()) reportMissed(missed, now)
        val report = sb.toString().trimEnd()
        lastReport = report
        report
    }

    private fun canExact(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            (context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager)?.canScheduleExactAlarms() != false

    private fun arm(am: AlarmManager, task: ScheduledTask.Task, triggerAt: Long, catchUp: Boolean) {
        val intent = Intent(context, TaskAlarmReceiver::class.java).apply {
            putExtra(EXTRA_CONVERSATION_ID, task.conversationId)
            putExtra(EXTRA_INSTRUCTION, task.instruction)
            putExtra(EXTRA_RAW, task.raw)
            putExtra(EXTRA_CATCH_UP, catchUp)
        }
        // requestCode = 行内容 hash：同一行永远映射到同一个闹钟，重排即覆盖
        val pi = PendingIntent.getBroadcast(
            context,
            task.raw.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val armed = runCatching {
            if (canExact()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                // Android 12+ 用户没给 SCHEDULE_EXACT_ALARM：退化为不精确（可能晚几分钟）
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
            true
        }.getOrDefault(false)
        if (!armed) {
            runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi) }
        }
    }

    /** 追加一条任务（写文件 + 立即排程）。返回写进去的那一行。 */
    suspend fun append(atMillis: Long, conversationId: Long, instruction: String): String =
        withContext(Dispatchers.IO) {
            val file = ScheduledTask.file(context.filesDir)
            file.parentFile?.mkdirs()
            val line = "at " + ScheduledTask.format(atMillis) + " -> $conversationId $instruction"
            val prefix = if (file.isFile && file.length() > 0 && !file.readText().endsWith("\n")) "\n" else ""
            file.appendText(prefix + line + "\n")
            line
        }

    /**
     * 追加一条**重复**任务（P1.3 步3）：规则表达式 → 算下一次时点 → 写入 `rrule … @ …` 行并立即排程。
     *
     * @param ruleExpression 如 `FREQ=DAILY;BYHOUR=9;BYMINUTE=0;TZ=Asia/Shanghai`
     * @return 成功返回写进去的那一行（含下一次 @ 时点）；规则非法返回 null（调用方给模型可行动错误）。
     */
    suspend fun appendRecurring(
        ruleExpression: String,
        conversationId: Long,
        instruction: String,
        now: Long = System.currentTimeMillis(),
        zone: java.util.TimeZone = java.util.TimeZone.getDefault(),
    ): String? = withContext(Dispatchers.IO) {
        val parsed = when (val rule = com.mobileagent.agent.schedule.RecurrenceRule.parse(
            ruleExpression,
            zone.toZoneId(),
        )) {
            is com.mobileagent.agent.schedule.RecurrenceRule.ParseResult.Rejected -> return@withContext null
            is com.mobileagent.agent.schedule.RecurrenceRule.ParseResult.Ok -> rule.spec
        }
        val next = com.mobileagent.agent.schedule.RecurrenceRule.nextAfter(now, parsed)
            ?: return@withContext null
        val file = ScheduledTask.file(context.filesDir)
        file.parentFile?.mkdirs()
        val line = ScheduledTask.formatRecurringLine(parsed, next, conversationId, instruction, parsed.zone())
        val prefix = if (file.isFile && file.length() > 0 && !file.readText().endsWith("\n")) "\n" else ""
        file.appendText(prefix + line + "\n")
        line
    }

    /** 取消一个任务行（按原文匹配；不存在的行返回 false）。 */
    suspend fun cancel(raw: String): Boolean = withContext(Dispatchers.IO) {
        val file = ScheduledTask.file(context.filesDir)
        if (!file.isFile) return@withContext false
        val text = runCatching { file.readText() }.getOrDefault("")
        if (text.lineSequence().none { it.trim() == raw.trim() }) return@withContext false
        file.writeText(ScheduledTask.removeLine(text, raw))
        true
    }

    /**
     * 任务因手机重启/App 长期未运行而错过：写 `triggers/missed.log` + 在对应会话里留一条提示。
     *
     * 用户要求：任务错过不能"静默消失"——以前超过 5 分钟容忍窗口后直接删行，
     * 用户完全不知道设过的任务为什么没跑（2026-10 体检 P0-7）。
     */
    private suspend fun reportMissed(missed: List<ScheduledTask.Task>, now: Long) {
        runCatching {
            val log = java.io.File(context.filesDir, "triggers/missed.log")
            log.parentFile?.mkdirs()
            val text = missed.joinToString("\n") { task ->
                ScheduledTask.format(now) + " missed at=" + ScheduledTask.format(task.atMillis) +
                    " conv=" + task.conversationId + " " + task.instruction.take(120)
            } + "\n"
            log.appendText(text)
        }
        missed.forEach { task ->
            runCatching {
                if (conversations.getConversation(task.conversationId) != null) {
                    conversations.addNoticeMessage(
                        task.conversationId,
                        "⏰ 定时任务错过：原定 " + ScheduledTask.format(task.atMillis) +
                            "「" + task.instruction.take(60) + "」——手机重启或 App 未运行导致，已从定时列表移除。",
                    )
                }
            }
        }
    }
}
