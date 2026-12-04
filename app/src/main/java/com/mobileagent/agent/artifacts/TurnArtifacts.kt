package com.mobileagent.agent.artifacts

import com.mobileagent.agent.workspace.WorkspaceChangesSummary
import com.mobileagent.data.sessionlog.SessionEventEnvelope
import com.mobileagent.tools.PresentedFile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * 一轮任务的「产物快照」：模型声明的交付文件 + 工作区实际改动（P0.3 聊天页轮末卡片）。
 *
 * 为什么单独建这个模型，而不是 UI 直接读 [WorkspaceChangesSummary] + `PresentedFile`：
 * 1. 两组数据来源不同（工作区 diff / present 工具），UI 不该知道去哪取、谁优先；
 * 2. 卡片要**在 App 重启后仍能看到最近一轮**，所以必须有一个可序列化进会话事件日志的稳定形状；
 * 3. 事件日志是"只写"的旁路证据，读模型是 UI 的事——本模型就是两者的边界。
 *
 * 注意：这里只放**用户能看懂的内容**（文件名 / 增删行数 / 模型给的说明），
 * 不放内部字段名、事件名、服务端信息（R12）。
 */
data class TurnArtifacts(
    /** 轮次序号（当前 RunCoordinator 恒为 1；保留字段，将来分轮次时不用改格式）。 */
    val turn: Int?,
    /** 本轮工作区绝对路径：改动文件是相对路径，打开文件时用它拼绝对路径。 */
    val cwd: String?,
    /** 改动文件（最多 [com.mobileagent.agent.workspace.WorkspaceChanges.MAX_FILES] 条）。 */
    val files: List<TurnArtifactFile>,
    /** 改动文件总数（可能大于 [files].size：超上限时只带前 N 条）。 */
    val total: Int,
    val added: Long,
    val deleted: Long,
    /** 模型用 present 工具声明的交付文件（绝对路径 + 说明）。 */
    val presented: List<TurnPresentedFile>,
) {
    /**
     * 是否"什么都没发生"——标题行三个数字全为 0 时整卡不显示。
     *
     * 判定把 [files] 也算进来：正常数据下 total>0 时 files 非空，但事件被截断/旧版本数据
     * 可能存在"有文件行、total 为 0"的形状，此时仍应显示，而不是把真实改动藏掉。
     */
    val isEmpty: Boolean
        get() = files.isEmpty() && presented.isEmpty() && total <= 0 && added <= 0L && deleted <= 0L
}

/**
 * 一个改动文件（事件日志里的稳定形状）。
 *
 * 没有"新增/修改/删除"字段：`git diff --numstat` 只给增删行数，
 * 动作由 UI 按"只增=新增 / 只删=删除 / 增删都有=修改"归一（见 [com.mobileagent.ui.chat] 的卡片）。
 * 不在这里编造一个拿不准的字段。
 */
data class TurnArtifactFile(
    /** 相对工作区的路径（工作区外为绝对路径），统一 '/' 分隔。 */
    val path: String,
    val display: String,
    val added: Long,
    val deleted: Long,
    /** 二进制文件（numstat 为 `-`，没有行数）。 */
    val binary: Boolean = false,
    /** 超过读取上限、只标记不统计行数。 */
    val oversized: Boolean = false,
)

/** 一条交付文件（模型给的说明可为空）。 */
data class TurnPresentedFile(
    val path: String,
    val description: String? = null,
)

/**
 * `turn_artifacts` 会话事件的编解码（纯函数，无 Android 依赖，可单测）。
 *
 * 设计原则（S11）：
 * - **写入稳定**：字段名固定、workspace/presented 两个键总是存在（workspace 可为 null），
 *   这样读取端能区分"合法的空产物"（本轮没交付/没改动，用于压掉上一轮旧卡）和"坏事件"（跳过）；
 * - **读取永不抛**：任何缺字段/类型错都退化为 null 或安全默认值——一条坏事件不能把整张卡片弄丢；
 * - **只认最后一条**：会话日志只追加，最近一轮在最末尾；解析失败继续往前找。
 */
object TurnArtifactsCodec {

    /**
     * 事件类型名（稳定字符串，跨版本回放依赖它）。
     * 只在 [com.mobileagent.agent.RunCoordinator] 收尾与调试工具里出现，**不进入 UI 文案**（R12）。
     */
    const val EVENT_TYPE = "turn_artifacts"

    private const val KEY_WORKSPACE = "workspace"
    private const val KEY_PRESENTED = "presented"

    /**
     * 把本轮产物编码成事件 payload。
     *
     * @param summary 工作区改动摘要；非 git 工作区或追踪失败时为 null。
     * @param presented 模型声明的交付文件（可为空）。
     */
    fun encode(summary: WorkspaceChangesSummary?, presented: List<PresentedFile>): JsonObject = buildJsonObject {
        put(
            KEY_WORKSPACE,
            if (summary == null) {
                JsonNull
            } else {
                buildJsonObject {
                    put("turn", summary.turn)
                    put("cwd", summary.cwd)
                    put("total", summary.total)
                    put("added", summary.added)
                    put("deleted", summary.deleted)
                    put(
                        "files",
                        buildJsonArray {
                            summary.files.forEach { file ->
                                add(
                                    buildJsonObject {
                                        put("path", file.path)
                                        put("display", file.display)
                                        put("added", file.added)
                                        put("deleted", file.deleted)
                                        // 只在为 true 时写，旧读取端不认识也能安全忽略。
                                        if (file.binary) put("binary", true)
                                        if (file.oversized) put("oversized", true)
                                    },
                                )
                            }
                        },
                    )
                }
            },
        )
        put(
            KEY_PRESENTED,
            buildJsonArray {
                presented.forEach { file ->
                    add(
                        buildJsonObject {
                            put("path", file.path)
                            file.description?.let { put("description", it) }
                        },
                    )
                }
            },
        )
    }

    /**
     * 解析事件 payload。
     *
     * @return 合法产物（含"合法空产物"）；null = 这个 payload 不是我们认识的形状（坏事件/旧事件），
     *         调用方应继续往前找更早的事件，而不是把 null 当成"本轮无产物"。
     */
    fun decode(payload: JsonObject?): TurnArtifacts? {
        if (payload == null) return null
        // 整段兜底：任何意外（极端畸形 JSON 等）都退化为 null，绝不把异常带到 UI 线程。
        return runCatching { decodeOrNull(payload) }.getOrNull()
    }

    /**
     * 在事件列表里找最近一轮的产物。
     *
     * 按 `seq` 显式排序（不依赖调用方给的列表顺序）：会话日志是追加写，
     * 最近一轮 `seq` 最大；解析失败就往前找，不让一条坏事件把整卡丢失。
     */
    fun latest(events: List<SessionEventEnvelope>): TurnArtifacts? {
        val candidates = events
            .filter { it.type == EVENT_TYPE }
            .sortedByDescending { it.seq }
        for (event in candidates) {
            val decoded = decode(event.payload)
            if (decoded != null) return decoded
        }
        return null
    }

    // ---------- 内部 ----------

    private fun decodeOrNull(payload: JsonObject): TurnArtifacts? {
        // 可辨识的 payload 至少要有 workspace / presented 之一。两者都没有 = 不是本事件的载荷，
        // 当作坏事件跳过（合法的空产物由 encode() 保证两个键都在）。
        if (!payload.containsKey(KEY_WORKSPACE) && !payload.containsKey(KEY_PRESENTED)) return null

        val workspace = when (val element = payload[KEY_WORKSPACE]) {
            // 缺省 / 显式 null：本轮没有工作区改动（非 git 工作区、追踪失败、或没改文件）
            null, is JsonNull -> null
            is JsonObject -> element
            // 类型错：不是我们写的形状，别拿半截数据当真 → 继续找更早的事件
            else -> return null
        }
        val presented = when (val element = payload[KEY_PRESENTED]) {
            null, is JsonNull -> emptyList()
            is JsonArray -> element.mapNotNull { it.toPresentedFile() }
            else -> return null
        }

        var turn: Int? = null
        var cwd: String? = null
        var total = 0
        var added = 0L
        var deleted = 0L
        val files = ArrayList<TurnArtifactFile>()
        if (workspace != null) {
            turn = workspace.intOrNull("turn")
            cwd = workspace.stringOrNull("cwd")
            total = workspace.intOrNull("total") ?: 0
            added = workspace.longOrNull("added") ?: 0L
            deleted = workspace.longOrNull("deleted") ?: 0L
            val filesArray = workspace["files"] as? JsonArray
            if (filesArray != null) {
                files += filesArray.mapNotNull { it.toArtifactFile() }
            }
        }
        return TurnArtifacts(
            turn = turn,
            cwd = cwd,
            files = files,
            total = total,
            added = added,
            deleted = deleted,
            presented = presented,
        )
    }

    private fun JsonElement.toArtifactFile(): TurnArtifactFile? {
        val obj = this as? JsonObject ?: return null
        val path = obj.stringOrNull("path")?.takeIf { it.isNotBlank() } ?: return null
        return TurnArtifactFile(
            path = path,
            display = obj.stringOrNull("display") ?: path,
            added = obj.longOrNull("added") ?: 0L,
            deleted = obj.longOrNull("deleted") ?: 0L,
            binary = obj.booleanOrNull("binary") ?: false,
            oversized = obj.booleanOrNull("oversized") ?: false,
        )
    }

    private fun JsonElement.toPresentedFile(): TurnPresentedFile? {
        val obj = this as? JsonObject ?: return null
        val path = obj.stringOrNull("path")?.takeIf { it.isNotBlank() } ?: return null
        return TurnPresentedFile(
            path = path,
            description = obj.stringOrNull("description"),
        )
    }

    // 字段类型不对 → null（安全默认），由调用方给兜底值；绝不因为一个字段类型不对整条事件失败。

    private fun JsonObject.stringOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.intOrNull(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.longOrNull(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.booleanOrNull(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull
}
