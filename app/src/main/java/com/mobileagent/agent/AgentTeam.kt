package com.mobileagent.agent

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 智能体团队（Agent Team）的本地运行时模型。
 *
 * 参考 CrewAI 的 Role/Task/Crew、AutoGen 的 Team/GroupChat、Claude Code 的
 * Agent teams（lead + teammates + 任务板 + 消息）。当前先落到手机本地：
 * - 主对话就是 Lead（总控），不再单独起一个 lead LLM；
 * - 每个任务 = 一个独立上下文的智能体（沿用 SubagentRunner）；
 * - 任务支持 depends_on（只能依赖前面的任务），完成后把结论作为交接消息传给后续任务；
 * - 状态存内存 StateFlow；同时落一份 JSON 快照到 filesDir/agent-teams/，
 *   进程重启后工作台仍能看到上一轮团队（聊天工具卡作为兜底）；
 *
 * 纯 Kotlin（只依赖 Context 做快照目录），不依赖 Compose，方便单测。
 */
@Serializable
enum class AgentRole(
    val id: String,
    val label: String,
    /** 注入子智能体 system prompt 的角色说明。 */
    val promptHint: String,
) {
    RESEARCHER(
        "researcher",
        "调研员",
        "你是团队里的调研员：只读检索/阅读，产出事实、路径、引用与关键结论；不要编造，不确定就标注不确定。",
    ),
    IMPLEMENTER(
        "implementer",
        "实现者",
        "你是团队里的实现者：产出可直接落盘的完整文件内容或补丁方案；你不能直接写工作区，由总控落盘和验证。",
    ),
    REVIEWER(
        "reviewer",
        "审查员",
        "你是团队里的审查员：重点找缺陷、边界、安全与回归风险；给证据和严重度，不做无依据的夸奖。",
    ),
    VERIFIER(
        "verifier",
        "验收员",
        "你是团队里的独立验收员：只读复核，逐条给 PASS/FAIL 和证据；不要相信总控的结论。",
    ),
    CRITIC(
        "critic",
        "对抗者",
        "你是团队里的对抗审查者：主动挑战方案与证据，提出反例和替代方案，帮助团队避免集体盲区。",
    ),
    ;

    companion object {
        fun fromId(raw: String?): AgentRole? =
            values().firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) }
                ?: values().firstOrNull { it.label == raw?.trim() }

        fun inferFromMode(mode: String): AgentRole = when (mode) {
            "draft" -> IMPLEMENTER
            "verify" -> VERIFIER
            else -> RESEARCHER
        }
    }
}

@Serializable
enum class TeamTaskStatus { PENDING, RUNNING, DONE, FAILED, SKIPPED }

/** 团队任务 = 一个独立子智能体的任务书 + 运行状态。 */
@Serializable
data class TeamTaskState(
    val index: Int,
    val title: String,
    val agentName: String,
    val role: AgentRole,
    val dependsOn: List<Int> = emptyList(),
    val status: TeamTaskStatus = TeamTaskStatus.PENDING,
    val summary: String = "",
    val error: String? = null,
    val transcript: String = "",
    val steps: Int = 0,
    val toolCalls: Int = 0,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val startedAt: Long = 0L,
    val finishedAt: Long = 0L,
) {
    val isFinished: Boolean get() = status == TeamTaskStatus.DONE || status == TeamTaskStatus.FAILED
}

@Serializable
data class TeamMessage(
    val id: String,
    val from: String,
    val to: String?,
    val kind: String,
    val text: String,
    val at: Long = System.currentTimeMillis(),
)

@Serializable
data class AgentTeamRun(
    val conversationId: Long,
    val teamName: String,
    val mission: String,
    val status: String = STATUS_RUNNING,
    val startedAt: Long = System.currentTimeMillis(),
    val finishedAt: Long = 0L,
    val leadName: String = "总控",
    val tasks: List<TeamTaskState> = emptyList(),
    val messages: List<TeamMessage> = emptyList(),
) {
    val total: Int get() = tasks.size
    val done: Int get() = tasks.count { it.status == TeamTaskStatus.DONE }
    val failed: Int get() = tasks.count { it.status == TeamTaskStatus.FAILED }
    val running: Int get() = tasks.count { it.status == TeamTaskStatus.RUNNING }
    val pending: Int get() = tasks.count { it.status == TeamTaskStatus.PENDING }
    val promptTokens: Int get() = tasks.sumOf { it.promptTokens }
    val completionTokens: Int get() = tasks.sumOf { it.completionTokens }
    val elapsedMs: Long
        get() = ((if (finishedAt > 0L) finishedAt else System.currentTimeMillis()) - startedAt)
            .coerceAtLeast(0L)

    companion object {
        const val STATUS_RUNNING = "running"
        const val STATUS_COMPLETED = "completed"
        const val STATUS_FAILED = "failed"
    }
}

/**
 * 团队运行仓库：spawn_agents 工具更新，聊天页/工作台读取。
 *
 * 双存储：
 * - 内存 StateFlow（UI 实时）；
 * - JSON 快照（filesDir/agent-teams/conv-<id>.json），进程重启/切会话后还能看上一轮团队；
 *   工具卡仍是最终兜底，快照损坏不影响聊天。
 */
object AgentTeamStore {

    private val _runs = MutableStateFlow<Map<Long, AgentTeamRun>>(emptyMap())
    val runs: StateFlow<Map<Long, AgentTeamRun>> = _runs.asStateFlow()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    @Volatile private var dir: File? = null
    private val lastPersistAt = HashMap<Long, Long>()

    /** App 启动/进入聊天页时调用一次；加载历史团队快照。无 Context 时纯内存（单测）。 */
    fun attach(context: Context) {
        if (dir != null) return
        val d = File(context.applicationContext.filesDir, "agent-teams")
        runCatching { d.mkdirs() }
        dir = d
        runCatching {
            d.listFiles()?.filter { it.isFile && it.name.startsWith("conv-") }?.forEach { f ->
                val id = f.name.removePrefix("conv-").removeSuffix(".json").toLongOrNull() ?: return@forEach
                runCatching { json.decodeFromString<AgentTeamRun>(f.readText()) }
                    .getOrNull()
                    ?.let { run -> if (run.conversationId == id) _runs.update { it + (id to run) } }
            }
        }
    }

    fun current(conversationId: Long?): AgentTeamRun? =
        conversationId?.let { _runs.value[it] }

    fun start(
        conversationId: Long,
        teamName: String,
        mission: String,
        tasks: List<TeamTaskState>,
    ): AgentTeamRun {
        val run = AgentTeamRun(
            conversationId = conversationId,
            teamName = teamName.ifBlank { "智能体团队" },
            mission = mission,
            tasks = tasks,
        )
        _runs.update { it + (conversationId to run) }
        persist(run, force = true)
        return run
    }

    fun update(conversationId: Long, transform: (AgentTeamRun) -> AgentTeamRun) {
        _runs.update { map ->
            val old = map[conversationId] ?: return@update map
            val next = transform(old)
            persist(next, force = next.status != old.status)
            map + (conversationId to next)
        }
    }

    fun updateTask(conversationId: Long, index: Int, transform: (TeamTaskState) -> TeamTaskState) {
        val oldStatus = current(conversationId)?.tasks?.firstOrNull { it.index == index }?.status
        update(conversationId) { run ->
            run.copy(tasks = run.tasks.map { if (it.index == index) transform(it) else it })
        }
        val newStatus = current(conversationId)?.tasks?.firstOrNull { it.index == index }?.status
        if (oldStatus != newStatus) {
            current(conversationId)?.let { persist(it, force = true) }
        }
    }

    fun appendTranscript(conversationId: Long, index: Int, line: String) {
        if (line.isBlank()) return
        updateTask(conversationId, index) { task ->
            val room = (MAX_TRANSCRIPT_CHARS - task.transcript.length).coerceAtLeast(0)
            if (room <= 1) task else task.copy(transcript = task.transcript + line.take(room - 1) + "\n")
        }
    }

    fun postMessage(
        conversationId: Long,
        from: String,
        to: String?,
        kind: String,
        text: String,
    ) {
        update(conversationId) { run ->
            val msg = TeamMessage(
                id = "${run.startedAt}-${run.messages.size}",
                from = from,
                to = to,
                kind = kind,
                text = text,
            )
            run.copy(messages = (run.messages + msg).takeLast(MAX_MESSAGES))
        }
        current(conversationId)?.let { persist(it, force = true) }
    }

    fun finish(conversationId: Long) {
        update(conversationId) { run ->
            val status = if (run.failed > 0) AgentTeamRun.STATUS_FAILED else AgentTeamRun.STATUS_COMPLETED
            val finalized = run.copy(status = status, finishedAt = System.currentTimeMillis())
            run.copy(
                status = finalized.status,
                finishedAt = finalized.finishedAt,
                messages = (finalized.messages + TeamMessage(
                    id = "${run.startedAt}-lead",
                    from = run.leadName,
                    to = null,
                    kind = "summary",
                    text = summaryLine(finalized),
                )).takeLast(MAX_MESSAGES),
            )
        }
        current(conversationId)?.let { persist(it, force = true) }
    }

    fun clear(conversationId: Long) {
        _runs.update { it - conversationId }
        runCatching { fileFor(conversationId)?.delete() }
    }

    private fun fileFor(conversationId: Long): File? =
        dir?.let { File(it, "conv-$conversationId.json") }

    private fun persist(run: AgentTeamRun, force: Boolean) {
        val d = dir ?: return
        val now = System.currentTimeMillis()
        if (!force && now - (lastPersistAt[run.conversationId] ?: 0L) < 1_500L) return
        lastPersistAt[run.conversationId] = now
        runCatching {
            d.mkdirs()
            val target = File(d, "conv-${run.conversationId}.json")
            val tmp = File(d, target.name + ".tmp")
            tmp.writeText(json.encodeToString(run))
            if (!tmp.renameTo(target)) {
                target.writeText(tmp.readText())
                tmp.delete()
            }
        }
    }

    /** 只给 UI 的一行总控收口，不写回模型上下文。 */
    private fun summaryLine(run: AgentTeamRun): String {
        val head = if (run.failed > 0) "团队完成，${run.failed} 个智能体失败" else "团队完成"
        return "$head：成功 ${run.done}/${run.total}，用时 ${formatDuration(run.elapsedMs)}" +
            if (run.promptTokens + run.completionTokens > 0) {
                "，用量 ${formatTokens(run.promptTokens)} / ${formatTokens(run.completionTokens)} tokens"
            } else {
                ""
            }
    }

    fun formatDuration(ms: Long): String =
        if (ms < 60_000L) {
            String.format(java.util.Locale.US, "%.1fs", ms / 1000.0)
        } else {
            "${ms / 60_000}min${(ms % 60_000) / 1000}s"
        }

    fun formatTokens(n: Int): String =
        if (n < 1_000) n.toString() else String.format(java.util.Locale.US, "%.1fk", n / 1_000.0)

    private const val MAX_TRANSCRIPT_CHARS = 6_000
    private const val MAX_MESSAGES = 24
}
