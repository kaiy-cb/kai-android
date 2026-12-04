package com.mobileagent.agent.workflow

import java.io.File
import java.io.FileOutputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * 工作流 journal 的**持久化层**（只追加 JSONL；DSH workflow run journal 的 KAI 简化版，MIT）。
 *
 * 文件：`files/workflows/wf-<runId>.jsonl`
 * - 第一行 header：完整 [WorkflowSpec]（runId/会话/团队名/任务书；唯一 spec 来源，事件里不重复）；
 * - 之后每行一个事件：step_started / step_finished / run_finished。
 *
 * 为什么这样设计（与 [com.mobileagent.agent.team.TeamBoardLog] 同思路）：
 * - 只追加 → 进程被杀也不会写坏历史；重放幂等（同一 step 后一条覆盖前一条）；
 * - fsync → "工具返回成功"意味着真的落盘，续跑不会读到幻觉；
 * - 半截行/坏行容忍 → 断电写一半时不至于整份 journal 作废；
 * - 版本化 header → 未来格式变更时明确"不兼容、只读不续跑"。
 */
class WorkflowLog(private val dir: File) {

    private val lock = Any()
    private val seqCache = HashMap<String, Long>()

    fun fileFor(runId: String): File = File(dir, "wf-$runId.jsonl")

    /** 懒创建目录；失败不抛（调用方拿到 false 后按"无法持久化"处理）。 */
    private fun ensureDir(): Boolean = runCatching { dir.isDirectory || dir.mkdirs() }.getOrDefault(false)

    /** 开始一次运行：写 header（一次成功即可；重复调用返回 false，避免覆盖历史）。 */
    fun start(spec: WorkflowSpec): Boolean = synchronized(lock) {
        if (spec.validate() != null) return false
        if (!ensureDir()) return false
        val file = fileFor(spec.runId)
        if (file.exists() && file.length() > 0L) return false
        val header = buildJsonObject {
            put("format", WorkflowSpec.FORMAT)
            put("version", WorkflowSpec.VERSION)
            put("runId", spec.runId)
            put("conversationId", spec.conversationId)
            put("teamName", spec.teamName)
            put("mission", spec.mission)
            put("createdAt", spec.createdAt)
            put("steps", STEPS_JSON.encodeToJsonElement(kotlinx.serialization.builtins.ListSerializer(WorkflowStep.serializer()), spec.steps))
        }
        appendLine(file, header.toString())
    }

    fun stepStarted(runId: String, stepId: Int, now: Long): Boolean = appendEvent(
        runId = runId,
        event = buildJsonObject {
            put("type", "step_started")
            put("step", stepId)
            put("ts", now)
        },
    )

    fun stepFinished(
        runId: String,
        stepId: Int,
        ok: Boolean,
        summary: String,
        error: String?,
        durationMs: Long,
        now: Long,
    ): Boolean = appendEvent(
        runId = runId,
        event = buildJsonObject {
            put("type", "step_finished")
            put("step", stepId)
            put("ok", ok)
            put("summary", summary.take(SUMMARY_CAP))
            put("error", error?.take(ERROR_CAP))
            put("durationMs", durationMs)
            put("ts", now)
        },
    )

    fun finish(runId: String, ok: Boolean, now: Long): Boolean = appendEvent(
        runId = runId,
        event = buildJsonObject {
            put("type", "run_finished")
            put("ok", ok)
            put("ts", now)
        },
    )

    /** 重放一份 journal；不存在/不兼容/读失败 → null（调用方按"没有记录"处理）。 */
    fun read(runId: String): WorkflowState? = synchronized(lock) {
        runCatching { readInternal(runId) }.getOrNull()
    }

    /** 该会话最新创建且**未结束**的运行（给"上次任务没跑完"的续跑提示用）。 */
    fun unfinished(conversationId: Long): WorkflowState? = synchronized(lock) {
        runCatching {
            allStates()
                .filter { it.spec.conversationId == conversationId && !it.isDone() }
                .maxByOrNull { it.spec.createdAt }
        }.getOrNull()
    }

    /** 该会话最近的运行（新→旧，给"查看上次/历史"用）。 */
    fun recent(conversationId: Long, limit: Int = 10): List<WorkflowState> = synchronized(lock) {
        runCatching {
            allStates()
                .filter { it.spec.conversationId == conversationId }
                .sortedByDescending { it.spec.createdAt }
                .take(limit.coerceIn(1, 50))
        }.getOrDefault(emptyList())
    }

    // ------------------------------------------------------------------ 内部

    private fun allStates(): List<WorkflowState> {
        val files = dir.listFiles { f -> f.isFile && f.name.startsWith("wf-") && f.name.endsWith(".jsonl") }
            ?: return emptyList()
        return files.mapNotNull { file ->
            val runId = file.name.removePrefix("wf-").removeSuffix(".jsonl")
            runCatching { readInternal(runId) }.getOrNull()
        }
    }

    private fun readInternal(runId: String): WorkflowState? {
        if (!RUN_ID.matches(runId)) return null
        val file = fileFor(runId)
        if (!file.isFile) return null
        val lines = runCatching { file.readLines() }.getOrNull() ?: return null
        if (lines.isEmpty()) return null
        val header = runCatching { Json.parseToJsonElement(lines[0]).jsonObject }.getOrNull() ?: return null
        if (header["format"]?.jsonPrimitive?.contentOrNull != WorkflowSpec.FORMAT) return null
        val version = header["version"]?.jsonPrimitive?.intOrNull ?: return null
        if (version != WorkflowSpec.VERSION) return null
        val headerRunId = header["runId"]?.jsonPrimitive?.contentOrNull ?: return null
        if (headerRunId != runId) return null
        val spec = runCatching {
            WorkflowSpec(
                runId = runId,
                conversationId = header["conversationId"]?.jsonPrimitive?.longOrNull ?: return null,
                teamName = header["teamName"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                mission = header["mission"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                steps = STEPS_JSON.decodeFromJsonElement(
                    kotlinx.serialization.builtins.ListSerializer(WorkflowStep.serializer()),
                    header["steps"] ?: return null,
                ),
                createdAt = header["createdAt"]?.jsonPrimitive?.longOrNull ?: 0L,
            )
        }.getOrNull() ?: return null
        if (spec.validate() != null) return null

        val states = LinkedHashMap<Int, WorkflowStepState>()
        spec.steps.forEach { states[it.id] = WorkflowStepState() }
        var finished = false
        var runOk = false
        // 从第 2 行起是事件；中间坏行/未知事件跳过（不因一行坏掉整份）。
        for (index in 1 until lines.size) {
            val element = runCatching { Json.parseToJsonElement(lines[index]).jsonObject }.getOrNull()
                ?: continue
            when (element["type"]?.jsonPrimitive?.contentOrNull) {
                "step_started" -> {
                    val id = element["step"]?.jsonPrimitive?.intOrNull ?: continue
                    if (id in states) states[id] = states[id]!!.copy(status = WorkflowStepStatus.RUNNING)
                }
                "step_finished" -> {
                    val id = element["step"]?.jsonPrimitive?.intOrNull ?: continue
                    if (id !in states) continue
                    val ok = element["ok"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
                    states[id] = WorkflowStepState(
                        status = if (ok) WorkflowStepStatus.DONE else WorkflowStepStatus.FAILED,
                        summary = element["summary"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        error = element["error"]?.jsonPrimitive?.contentOrNull,
                        durationMs = element["durationMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                    )
                }
                "run_finished" -> {
                    finished = true
                    runOk = element["ok"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
                }
                else -> Unit
            }
        }
        return WorkflowState(spec = spec, steps = states, finished = finished, ok = runOk)
    }

    private fun appendEvent(runId: String, event: JsonObject): Boolean = synchronized(lock) {
        if (!RUN_ID.matches(runId)) return false
        val file = fileFor(runId)
        if (!file.isFile) return false
        val seq = (seqCache[runId] ?: scanLastSeq(file)) + 1
        val withSeq = buildJsonObject {
            put("v", WorkflowSpec.VERSION)
            put("seq", seq)
            event.forEach { (key, value) -> put(key, value) }
        }
        val ok = appendLine(file, withSeq.toString())
        if (ok) seqCache[runId] = seq
        ok
    }

    private fun scanLastSeq(file: File): Long {
        val lastLine = runCatching {
            file.useLines { lines -> lines.lastOrNull { it.isNotBlank() } }
        }.getOrNull() ?: return 0L
        val element = runCatching { Json.parseToJsonElement(lastLine).jsonObject }.getOrNull() ?: return 0L
        return element["seq"]?.jsonPrimitive?.longOrNull ?: 0L
    }

    private fun appendLine(file: File, line: String): Boolean = synchronized(lock) {
        runCatching {
            if (!ensureDir()) return false
            FileOutputStream(file, true).use { out ->
                out.write(line.toByteArray(Charsets.UTF_8))
                out.write('\n'.code)
                out.flush()
                out.fd.sync()
            }
            true
        }.getOrDefault(false)
    }

    private companion object {
        val RUN_ID = Regex("^[A-Za-z0-9_-]{1,64}$")
        const val SUMMARY_CAP = 20_000
        const val ERROR_CAP = 2_000
        val STEPS_JSON = Json { ignoreUnknownKeys = true }
    }
}
