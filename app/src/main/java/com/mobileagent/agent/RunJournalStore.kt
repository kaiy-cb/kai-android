package com.mobileagent.agent

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 运行日志（断点续跑用）：每个会话一份 `files/run-journal/conv-<id>.json`。
 *
 * 为什么需要它（2026-10-27 用户要求「持久任务队列 + 断点续跑 + 后台常驻」）：
 * Android 随时可能把 App 杀掉，AgentLoop 的内存状态会丢；但任务并没有真正完成。
 * 这里在任务开始/每一步/结束时落一份轻量进度（不含消息正文，正文仍在 Room 里），
 * 下次打开 App 时如果发现"状态还是 running、但进程里没有在跑"，就提示用户「继续」。
 *
 * 设计取舍：
 * - 只存最小事实（步数/状态/最近一句文本），不复制消息/上下文，避免双份数据不一致；
 * - 进程被杀时来不及写 finish，状态停留在 running —— 这正是"需要续跑"的信号；
 * - 用户忽略/重新发送后 [dismiss] 删除日志；下一轮任务会覆盖同一文件。
 */
@Serializable
data class RunJournal(
    val conversationId: Long,
    val runId: String,
    val userText: String,
    val startedAt: Long,
    val updatedAt: Long,
    /** running | completed | failed | cancelled */
    val status: String,
    val step: Int = 0,
    val lastText: String? = null,
    /** 用户选的档位 / 实际生效档位（自动档两者不同，便于 A/B 分组）。 */
    val requestedLevel: String? = null,
    val effectiveLevel: String? = null,
    /** 工具调用累计次数。 */
    val toolCalls: Int = 0,
    /** 累计输入 tokens（每步实际请求的 prompt tokens 之和，对应 API 计费口径）。 */
    val promptTokens: Long = 0,
    /** 累计输出 tokens。 */
    val completionTokens: Long = 0,
    /** 结束时间（running 时为 null）。 */
    val finishedAt: Long? = null,
) {
    val isUnfinished: Boolean get() = status == "running"
}

object RunJournalStore {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun dir(context: Context): File = File(context.filesDir, "run-journal")

    private fun file(context: Context, conversationId: Long): File =
        File(dir(context), "conv-$conversationId.json")

    @Synchronized
    fun begin(
        context: Context,
        conversationId: Long,
        runId: String,
        userText: String,
        requestedLevel: String? = null,
        effectiveLevel: String? = null,
    ) {
        runCatching {
            val now = System.currentTimeMillis()
            write(
                context,
                RunJournal(
                    conversationId = conversationId,
                    runId = runId,
                    userText = userText.trim().take(500),
                    startedAt = now,
                    updatedAt = now,
                    status = "running",
                    requestedLevel = requestedLevel,
                    effectiveLevel = effectiveLevel,
                ),
            )
        }
    }

    @Synchronized
    fun update(
        context: Context,
        conversationId: Long,
        runId: String,
        step: Int,
        lastText: String? = null,
        toolCalls: Int? = null,
        promptTokens: Long? = null,
        completionTokens: Long? = null,
    ) {
        runCatching {
            val current = read(context, conversationId) ?: return@runCatching
            if (current.runId != runId) return@runCatching
            write(
                context,
                current.copy(
                    updatedAt = System.currentTimeMillis(),
                    step = step,
                    lastText = lastText?.trim()?.take(400) ?: current.lastText,
                    toolCalls = toolCalls ?: current.toolCalls,
                    promptTokens = promptTokens ?: current.promptTokens,
                    completionTokens = completionTokens ?: current.completionTokens,
                ),
            )
        }
    }

    @Synchronized
    fun finish(context: Context, conversationId: Long, runId: String, status: String) {
        runCatching {
            val current = read(context, conversationId) ?: return@runCatching
            if (current.runId != runId) return@runCatching
            write(
                context,
                current.copy(
                    updatedAt = System.currentTimeMillis(),
                    status = status,
                    finishedAt = System.currentTimeMillis(),
                ),
            )
        }
    }

    /** 读取当前任务日志（调试/指标导出用）。 */
    @Synchronized
    fun snapshot(context: Context, conversationId: Long): RunJournal? = read(context, conversationId)

    /** 某会话尚未完成的任务日志（进程被杀留下的 running）。 */
    @Synchronized
    fun unfinished(context: Context, conversationId: Long): RunJournal? =
        read(context, conversationId)?.takeIf { it.isUnfinished }

    /** 用户点了「忽略」/开始新任务：删除该会话日志。 */
    @Synchronized
    fun dismiss(context: Context, conversationId: Long) {
        runCatching { file(context, conversationId).delete() }
    }

    private fun read(context: Context, conversationId: Long): RunJournal? = runCatching {
        val f = file(context, conversationId)
        if (!f.isFile) null else json.decodeFromString<RunJournal>(f.readText())
    }.getOrNull()

    private fun write(context: Context, journal: RunJournal) {
        val d = dir(context)
        d.mkdirs()
        file(context, journal.conversationId).writeText(json.encodeToString(journal))
    }
}
