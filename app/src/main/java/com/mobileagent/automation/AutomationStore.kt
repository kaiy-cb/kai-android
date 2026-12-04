package com.mobileagent.automation

import android.content.Context
import com.mobileagent.agent.NotificationTrigger
import com.mobileagent.agent.ScheduledTask
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 任务自动化（定时任务 / 通知触发）的读取与删除。
 *
 * 背景（UI/UX 审计结论）：这两个能力早就有了——`files/triggers/schedules.txt` 与
 * `files/triggers/notifications.txt`——但界面上只有设置页一行引导，用户根本不知道
 * 它们存在、也改不动。这里把"读列表 / 取消 / 删除"做成正式能力；新建走
 * [com.mobileagent.service.ScheduleManager.append]（定时）与后续的规则编辑器（触发）。
 *
 * 语义说明：
 * - 定时任务：文件里一行 = 一个待执行任务；删掉行 = 取消（到点时会核对行是否还在）。
 * - 通知触发：文件里一行 = 一条规则；删掉行 = 停止该规则（router 按 mtime 自动重载）。
 *
 * 只改这两个文件，不新增存储；所有读写都在 IO 线程，写失败返回 false 由界面提示。
 */
@Singleton
class AutomationStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    data class Snapshot(
        val schedules: List<ScheduledTask.Task> = emptyList(),
        val scheduleBad: List<String> = emptyList(),
        val triggers: List<NotificationTrigger.Rule> = emptyList(),
        val triggerBad: List<String> = emptyList(),
        /** 最近因手机重启/App 未运行而错过的定时任务（来自 triggers/missed.log，最新在前）。 */
        val missed: List<String> = emptyList(),
        val scheduleFile: String = "",
        val triggerFile: String = "",
    ) {
        val total: Int get() = schedules.size + triggers.size
    }

    suspend fun load(): Snapshot = withContext(Dispatchers.IO) {
        val scheduleFile = ScheduledTask.file(context.filesDir)
        val triggerFile = NotificationTrigger.rulesFile(context.filesDir)
        val scheduleParsed = runCatching {
            if (scheduleFile.isFile) ScheduledTask.parse(scheduleFile.readText())
            else ScheduledTask.Parsed(emptyList(), emptyList())
        }.getOrElse { ScheduledTask.Parsed(emptyList(), listOf("定时任务文件读取失败：${it.message}")) }
        val triggerParsed = runCatching {
            if (triggerFile.isFile) NotificationTrigger.parse(triggerFile.readText())
            else NotificationTrigger.Parsed(emptyList(), emptyList())
        }.getOrElse { NotificationTrigger.Parsed(emptyList(), listOf("触发规则文件读取失败：${it.message}")) }
        // 错过的定时任务：后台在 reschedule() 时写 missed.log，这里只读最近几条给界面看。
        val missed = runCatching {
            val f = File(context.filesDir, "triggers/missed.log")
            if (f.isFile && f.length() <= 64 * 1024) parseMissedLogLines(f.readText(), limit = 8) else emptyList()
        }.getOrDefault(emptyList())
        Snapshot(
            schedules = scheduleParsed.tasks.sortedBy { it.atMillis },
            scheduleBad = scheduleParsed.badLines,
            triggers = triggerParsed.rules,
            triggerBad = triggerParsed.badLines,
            missed = missed,
            scheduleFile = scheduleFile.absolutePath,
            triggerFile = triggerFile.absolutePath,
        )
    }

    /** 取消一条定时任务（按原文删行）；文件不存在或没变化返回 false。 */
    suspend fun cancelSchedule(raw: String): Boolean =
        withContext(Dispatchers.IO) { removeRawLine(ScheduledTask.file(context.filesDir), raw) }

    /** 删除一条通知触发规则（按原文删行）；文件不存在或没变化返回 false。 */
    suspend fun deleteTrigger(raw: String): Boolean =
        withContext(Dispatchers.IO) { removeRawLine(NotificationTrigger.rulesFile(context.filesDir), raw) }

    private fun removeRawLine(file: File, raw: String): Boolean {
        if (!file.isFile) return false
        val text = runCatching { file.readText() }.getOrNull() ?: return false
        val target = raw.trim()
        val next = text.lineSequence()
            .filterNot { it.trim() == target }
            .joinToString("\n")
        if (next == text) return false
        return runCatching { file.writeText(next) }.isSuccess
    }
}

/**
 * 解析错过的定时任务日志（纯函数，可单测）。
 *
 * 原始行由 `ScheduleManager.reportMissed()` 追加：
 * `2026-10-24 22:35 missed at=2026-10-24 09:00 conv=12 指令`
 * 返回**最新在前**的可读行（文件是追加写，最新在末尾）。
 */
internal fun parseMissedLogLines(text: String, limit: Int = 8): List<String> {
    if (text.isBlank() || limit <= 0) return emptyList()
    return text.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toList()
        .takeLast(limit)
        .reversed()
        .map { line ->
            line.replace(" missed at=", " · 原定 ")
                .replace(" conv=", " · 会话 ")
        }
}
