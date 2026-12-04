package com.mobileagent.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.mobileagent.agent.RunCoordinator
import com.mobileagent.agent.ScheduledTask
import com.mobileagent.data.repo.ConversationRepository
import dagger.hilt.android.AndroidEntryPoint
import java.io.File
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 定时任务到点的投递入口（P2-11）。
 *
 * 到点要做四件事，顺序有讲究：
 * 1. **先核对任务行还在文件里**——用户删了行 = 取消，闹钟到点什么都不做；
 * 2. 会话还在才投递（会话被删了就当取消，顺手把行删掉）；
 * 3. **投递成功之后**才从文件删行——一次性语义仍成立（成功即消失，不会重复触发），
 *    但投递抛异常时保留任务行，下次重排会补投（不丢任务）；
 * 4. 投递 = 把指令作为用户消息发进那个会话（和用户手打一样走完整 Agent 流程），
 *    并写审计账。进程可能是闹钟唤醒的（App 没开着），Hilt 会先建好依赖。
 */
@AndroidEntryPoint
class TaskAlarmReceiver : BroadcastReceiver() {

    @Inject
    lateinit var runCoordinator: RunCoordinator

    @Inject
    lateinit var conversations: ConversationRepository

    /** P1.3 步3：重复任务触发后把行推进到下一次，并重排闹钟。 */
    @Inject
    lateinit var scheduleManager: ScheduleManager

    override fun onReceive(context: Context, intent: Intent) {
        val conversationId = intent.getLongExtra(ScheduleManager.EXTRA_CONVERSATION_ID, -1L)
        val instruction = intent.getStringExtra(ScheduleManager.EXTRA_INSTRUCTION).orEmpty()
        val raw = intent.getStringExtra(ScheduleManager.EXTRA_RAW).orEmpty()
        val catchUp = intent.getBooleanExtra(ScheduleManager.EXTRA_CATCH_UP, false)
        if (conversationId <= 0L || instruction.isBlank() || raw.isBlank()) return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val trace = try {
                deliver(context, conversationId, instruction, raw, catchUp)
            } catch (t: Throwable) {
                "ERR ${t.javaClass.simpleName}: ${t.message}"
            } finally {
                pending.finish()
            }
            appendDebugTrace(context, trace)
        }
    }

    private suspend fun deliver(
        context: Context,
        conversationId: Long,
        instruction: String,
        raw: String,
        catchUp: Boolean,
    ): String {
        val file = ScheduledTask.file(context.filesDir)
        val text = if (file.isFile) runCatching { file.readText() }.getOrDefault("") else ""
        if (text.lineSequence().none { it.trim() == raw.trim() }) {
            return "SKIP cancelled(removed): $raw"
        }
        if (conversations.getConversation(conversationId) == null) {
            // 会话已被用户删掉 = 取消：删掉这一行，别让下次重排又把闹钟排回来
            removeScheduleLine(file, raw)
            return "SKIP missing conversation=$conversationId raw=$raw"
        }
        // 先投递、成功后才改文件：投递抛异常时保留任务行（不丢任务，下次重排补投）。
        runCoordinator.send(conversationId, instruction)
        // P1.3 步3：触发后决定"删行"还是"推进到下一次"（一次性任务仍是删行，旧行为不变）。
        val task = runCatching {
            ScheduledTask.parse(text, java.util.TimeZone.getDefault()).tasks.firstOrNull { it.raw.trim() == raw.trim() }
        }.getOrNull()
        val plan = if (task == null) {
            ScheduledTask.FirePlan.Remove("任务行已无法解析")
        } else {
            ScheduledTask.afterFire(task, System.currentTimeMillis(), java.util.TimeZone.getDefault(), catchUp)
        }
        when (plan) {
            is ScheduledTask.FirePlan.Remove -> removeScheduleLine(file, raw)
            is ScheduledTask.FirePlan.Reschedule -> {
                replaceScheduleLine(file, raw, plan.newRaw)
                // 行已推进到下一次；重排闹钟（幂等）。失败不阻断：下次启动/下一轮任务结束会再排。
                runCatching { scheduleManager.reschedule() }
            }
        }
        runCatching {
            com.mobileagent.util.AuditLog.record(
                context = context,
                toolName = "scheduled_task",
                argumentsJson = "{\"conversationId\":$conversationId}",
                ok = true,
                resultPreview = instruction,
                elapsedMs = 0L,
            )
        }
        val planText = when (plan) {
            is ScheduledTask.FirePlan.Remove -> "REMOVED(" + plan.reason + ")"
            is ScheduledTask.FirePlan.Reschedule ->
                "RESCHEDULED next=" + ScheduledTask.format(plan.nextAtMillis)
        }
        return "FIRE conversationId=$conversationId $planText instruction=${instruction.take(100)}"
    }

    /**
     * 从 schedules.txt 删掉一行。
     *
     * 删之前**重新读最新内容**：多个闹钟可能同时到点，各自只删自己那一行，
     * 不覆盖对方刚写完的结果（[fileMutex] 串行化同进程内的读改写）。
     */
    private suspend fun removeScheduleLine(file: File, raw: String) {
        fileMutex.withLock {
            val current = if (file.isFile) runCatching { file.readText() }.getOrDefault("") else ""
            if (current.lineSequence().none { it.trim() == raw.trim() }) return@withLock
            runCatching { file.writeText(ScheduledTask.removeLine(current, raw)) }
        }
    }

    /** 重复任务：把旧行原地替换成"下一次触发"的新行（与删除同样受 [fileMutex] 保护）。 */
    private suspend fun replaceScheduleLine(file: File, raw: String, newRaw: String) {
        fileMutex.withLock {
            val current = if (file.isFile) runCatching { file.readText() }.getOrDefault("") else ""
            if (current.lineSequence().none { it.trim() == raw.trim() }) return@withLock
            runCatching { file.writeText(ScheduledTask.replaceLine(current, raw, newRaw)) }
        }
    }

    private fun appendDebugTrace(context: Context, trace: String) {
        if (!com.mobileagent.BuildConfig.DEBUG) return
        runCatching {
            val dir = context.getExternalFilesDir(null) ?: return
            val f = File(dir, "debug_schedule.txt")
            if (f.exists() && f.length() > 20_000) f.delete()
            val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
            f.appendText("$t $trace\n")
        }
    }

    private companion object {
        /** 同一进程内多个闹钟可能同时到点：串行化 schedules.txt 的读改写，避免互相覆盖。 */
        val fileMutex = Mutex()
    }
}
