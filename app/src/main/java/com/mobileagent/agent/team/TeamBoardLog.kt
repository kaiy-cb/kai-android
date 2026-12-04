package com.mobileagent.agent.team

import java.io.File
import java.io.FileOutputStream
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 团队任务板的持久化层：**只追加 JSONL 事件日志**（P1.3，仿 `data/sessionlog/SessionEventLog`；
 * 设计来源同一份 DSH 文档（思路参考，按 KAI 场景重写）。
 *
 * 为什么是"只追加 + 全量快照"而不是就地改文件：
 * - 每次任务变更写一条**完整** `SharedTask` 快照事件（不是 diff）：回放简单、不会出现
 *   "diff 应用失败导致状态半新半旧"；64 个任务的日志体积可忽略。
 * - 只追加 + `fd.sync()`：崩溃后最多丢最后一条未落盘事件，已声称提交的事件不会消失。
 * - header 版本化：以后字段语义变化时 +1，旧客户端遇到新版本**只读不写**，绝不猜。
 *
 * 文件：`<dir>/team-<conversationId>.jsonl`（任务板按会话隔离，不同会话互不影响）
 * - 第一行 header：`{"format":"kai-team-board","version":1,"conversationId":N,"createdAt":ms}`
 * - 之后每行一个事件：
 *   `{"v":1,"seq":n,"ts":ms,"type":"task_created|task_updated|mail_sent","payload":{...}}`
 * - 任务事件 payload：`{"task":{...SharedTask 全量快照...}}`
 * - 邮箱事件 payload：`{"mail":{...TeamMail...}}`
 *
 * 纪律（S11）与 [SessionEventLog] 一致：
 * - append 失败返回 false，**绝不抛给调用方**（任务板写失败不能把主任务打崩）；
 * - read 失败返回空结果 + 标志，不抛；
 * - 崩溃留下的半截最后一行：读取时忽略并标 `trailingPartialDropped`，追加前先截断修复，
 *   否则新事件会拼到半截 JSON 后面变成永久坏行；
 * - 版本/格式不兼容（或文件其实属于别的会话）：`incompatible = true`，不返回事件、不追加。
 *
 * 线程安全：同一实例上 append/read 串行（synchronized）。跨进程/多实例并发不是本层职责
 * （KAI 里一个会话的任务板只有一个 store 持有者）。
 */

/** 团队任务板日志格式标识；不匹配即视为别人的文件，只读不写。 */
const val TEAM_BOARD_FORMAT = "kai-team-board"

/** 当前写入版本；改字段语义时 +1 并补迁移说明（旧文件由 read 的 incompatible 保护）。 */
const val TEAM_BOARD_VERSION = 1

/** 事件类型常量（字符串稳定，便于跨版本回放）。 */
object TeamBoardEventType {
    const val TASK_CREATED = "task_created"
    const val TASK_UPDATED = "task_updated"
    const val MAIL_SENT = "mail_sent"
}

/** 日志第一行：格式 + 版本 + 会话归属。 */
@Serializable
data class TeamBoardHeader(
    val format: String,
    val version: Int,
    val conversationId: Long,
    val createdAt: Long,
)

/** 一行事件（seq 同实例内单调递增；进程重启后由文件末尾最大 seq 恢复）。 */
@Serializable
data class TeamBoardEvent(
    /** 事件格式版本（与 header 同代；未来版本拒绝读取，避免把新格式当旧格式解释）。 */
    @SerialName("v") val version: Int = TEAM_BOARD_VERSION,
    val seq: Long,
    val ts: Long,
    val type: String,
    val payload: JsonObject = JsonObject(emptyMap()),
)

/**
 * 回放结果。
 *
 * [tasks] 是**最后快照**（同 id 后写覆盖先写，按 id 升序返回，含 DELETED 墓碑：
 * 墓碑是回放/审计的一部分，由 [SharedTaskLogic.views] 决定不展示）；
 * [mails] 按事件顺序返回。
 */
data class BoardRead(
    val tasks: List<SharedTask> = emptyList(),
    val mails: List<TeamMail> = emptyList(),
    /** 崩溃留下的半截最后一行已被忽略（已提交事件不受影响）。 */
    val trailingPartialDropped: Boolean = false,
    /** 版本/格式不兼容：不要读事件、不要追加（避免把新格式写进旧文件）。 */
    val incompatible: Boolean = false,
)

/**
 * 单个会话团队成员任务板的物理层：只负责文件、header、seq、追加与读取。
 *
 * @param dir 任务板目录（通常是 `files/team-board`），不存在时首次 append 自动创建。
 * @param clock 时间源（测试注入固定时钟）。
 * @param json 序列化配置（默认忽略未知字段 + 写默认值 + 省略 null，便于向后兼容）。
 */
class TeamBoardLog(
    private val dir: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    },
) {

    private val lock = Any()

    /** 每个会话已写入的最大 seq（进程内缓存；进程重启后由首次 append 扫描文件恢复）。 */
    private val lastSeq = HashMap<Long, Long>()

    /** 已确认过 header 可写的会话（避免每次 append 都重读文件）。 */
    private val headerChecked = HashSet<Long>()

    fun fileFor(conversationId: Long): File = File(dir, "team-$conversationId.jsonl")

    /**
     * 追加一条任务事件（[created] = true → `task_created`，否则 `task_updated`）。
     * 返回是否成功；异常被吞掉（日志失败绝不能影响主流程）。
     */
    fun appendTask(conversationId: Long, task: SharedTask, created: Boolean): Boolean = appendEvent(
        conversationId = conversationId,
        type = if (created) TeamBoardEventType.TASK_CREATED else TeamBoardEventType.TASK_UPDATED,
        payload = buildJsonObject {
            put("task", json.parseToJsonElement(json.encodeToString(SharedTask.serializer(), task)))
        },
    )

    /** 追加一封邮箱事件；返回是否成功。 */
    fun appendMail(conversationId: Long, mail: TeamMail): Boolean = appendEvent(
        conversationId = conversationId,
        type = TeamBoardEventType.MAIL_SENT,
        payload = buildJsonObject {
            put("mail", json.parseToJsonElement(json.encodeToString(TeamMail.serializer(), mail)))
        },
    )

    /**
     * 回放一个会话的任务板；文件不存在/为空 → 空结果（不是错误）。
     *
     * 坏行（非最后一行）忽略但继续；最后一行且不以换行结尾 → 视为崩溃半截并标记。
     * 版本/格式不识别 → 返回空 + `incompatible = true`（且不追加）。
     */
    fun read(conversationId: Long): BoardRead = synchronized(lock) {
        // read 失败（IO 异常/坏文件）返回空结果，绝不抛给调用方。
        runCatching { readInternal(conversationId) }.getOrDefault(BoardRead())
    }

    // ---------- 内部：追加 ----------

    private fun appendEvent(conversationId: Long, type: String, payload: JsonObject): Boolean =
        synchronized(lock) {
            runCatching {
                if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) return@synchronized false
                val file = fileFor(conversationId)
                // 崩溃留下的半截最后一行：先截断到最后一个换行，否则新事件会拼到半截 JSON 后面。
                if (!repairTrailingPartialLine(file)) return@synchronized false
                if (!ensureWritableHeader(conversationId, file)) return@synchronized false
                val seq = nextSeq(conversationId, file)
                val event = TeamBoardEvent(
                    seq = seq,
                    ts = clock(),
                    type = type,
                    payload = payload,
                )
                val line = json.encodeToString(TeamBoardEvent.serializer(), event) + "\n"
                FileOutputStream(file, true).use { out ->
                    out.write(line.toByteArray(Charsets.UTF_8))
                    out.flush()
                    // 关键：断电/进程被杀时，不丢已声称提交的事件
                    out.fd.sync()
                }
                lastSeq[conversationId] = seq
                true
            }.getOrDefault(false)
        }

    /**
     * 丢弃崩溃留下的半截最后一行（文件不以换行结尾时，截断到最后一个换行）。
     * 已完整写入（以换行结尾）的事件绝不动。返回 false = 修复失败（此时不能再追加）。
     */
    private fun repairTrailingPartialLine(file: File): Boolean {
        if (!file.exists() || file.length() == 0L) return true
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return false
        if (bytes.isEmpty() || bytes.last() == '\n'.code.toByte()) return true
        val lastNewline = bytes.indexOfLast { it == '\n'.code.toByte() }
        val keep = if (lastNewline >= 0) lastNewline + 1 else 0
        return runCatching {
            FileOutputStream(file, false).use { out ->
                out.write(bytes, 0, keep)
                out.flush()
                out.fd.sync()
            }
        }.isSuccess
    }

    /**
     * 确保目标文件有**可写** header：不存在/空文件则写入新 header；
     * 已存在则校验格式/版本/会话归属，不兼容或损坏一律拒绝追加（绝不污染证据）。
     */
    private fun ensureWritableHeader(conversationId: Long, file: File): Boolean {
        if (file.exists() && file.length() > 0) {
            if (conversationId in headerChecked) return true
            return when (checkHeader(file, conversationId)) {
                HeaderCheck.WRITABLE -> {
                    headerChecked += conversationId
                    true
                }
                HeaderCheck.CORRUPT, HeaderCheck.INCOMPATIBLE -> false
            }
        }
        val header = TeamBoardHeader(
            format = TEAM_BOARD_FORMAT,
            version = TEAM_BOARD_VERSION,
            conversationId = conversationId,
            createdAt = clock(),
        )
        return runCatching {
            FileOutputStream(file, false).use { out ->
                out.write(
                    (json.encodeToString(TeamBoardHeader.serializer(), header) + "\n")
                        .toByteArray(Charsets.UTF_8),
                )
                out.flush()
                out.fd.sync()
            }
            headerChecked += conversationId
            lastSeq[conversationId] = 0L
            true
        }.getOrDefault(false)
    }

    private enum class HeaderCheck { WRITABLE, CORRUPT, INCOMPATIBLE }

    /** 只读第一行做 header 判定；读不到/坏行按 CORRUPT（不往里写）。 */
    private fun checkHeader(file: File, conversationId: Long): HeaderCheck {
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return HeaderCheck.CORRUPT
        val firstLine = text.lineSequence().firstOrNull { it.isNotBlank() } ?: return HeaderCheck.CORRUPT
        val header = runCatching {
            json.decodeFromString(TeamBoardHeader.serializer(), firstLine)
        }.getOrNull() ?: return HeaderCheck.INCOMPATIBLE
        if (header.format != TEAM_BOARD_FORMAT) return HeaderCheck.INCOMPATIBLE
        if (header.version <= 0 || header.version > TEAM_BOARD_VERSION) return HeaderCheck.INCOMPATIBLE
        // 文件名说这是 conv-<n> 的板子，header 却写着别的会话 → 复制/损坏，只读不写。
        if (header.conversationId != conversationId) return HeaderCheck.INCOMPATIBLE
        return HeaderCheck.WRITABLE
    }

    /** 下一条 seq；进程内缓存优先，重启后扫描文件取最大 seq（半截最后一行自然被忽略）。 */
    private fun nextSeq(conversationId: Long, file: File): Long {
        lastSeq[conversationId]?.let { return it + 1 }
        val scanned = scanLastSeq(file)
        lastSeq[conversationId] = scanned
        return scanned + 1
    }

    private fun scanLastSeq(file: File): Long {
        if (!file.exists() || file.length() == 0L) return 0L
        return runCatching {
            file.readLines(Charsets.UTF_8).asSequence()
                .drop(1) // header
                .filter { it.isNotBlank() }
                .mapNotNull { line ->
                    runCatching { json.decodeFromString(TeamBoardEvent.serializer(), line).seq }
                        .getOrNull()
                }
                .maxOrNull() ?: 0L
        }.getOrDefault(0L)
    }

    // ---------- 内部：回放 ----------

    private fun readInternal(conversationId: Long): BoardRead {
        val file = fileFor(conversationId)
        if (!file.exists() || file.length() == 0L) return BoardRead()
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return BoardRead()
        val endsWithNewline = text.endsWith('\n')
        val rawLines = text.split('\n')
        // 以 "\n" 结尾时 split 会多出一个空串；同时用 endsWithNewline 判断"最后一行是否半截"。
        val lines = if (endsWithNewline) rawLines.dropLast(1) else rawLines

        // 回放：同 id 后写覆盖先写（最后快照）；只有这两种任务事件 + 邮箱事件参与回放。
        val tasks = LinkedHashMap<Int, SharedTask>()
        val mails = ArrayList<TeamMail>()
        var partialDropped = false

        for ((index, line) in lines.withIndex()) {
            if (line.isBlank()) continue
            val isLast = index == lines.lastIndex
            if (index == 0) {
                val header = runCatching {
                    json.decodeFromString(TeamBoardHeader.serializer(), line)
                }.getOrNull() ?: return BoardRead(incompatible = true)
                if (header.format != TEAM_BOARD_FORMAT) return BoardRead(incompatible = true)
                if (header.version <= 0 || header.version > TEAM_BOARD_VERSION) {
                    return BoardRead(incompatible = true)
                }
                if (header.conversationId != conversationId) return BoardRead(incompatible = true)
                continue
            }
            val event = runCatching {
                json.decodeFromString(TeamBoardEvent.serializer(), line)
            }.getOrNull()
            if (event == null) {
                // 只有"最后一行且文件没有换行结尾"才算崩溃半截；中间坏行是文件损坏，忽略但继续。
                if (isLast && !endsWithNewline) partialDropped = true
                continue
            }
            if (event.version <= 0 || event.version > TEAM_BOARD_VERSION) {
                // 未来版本事件：整体按不兼容处理（不返回半截状态，免得调用方拿旧逻辑解释新数据）。
                return BoardRead(incompatible = true)
            }
            when (event.type) {
                TeamBoardEventType.TASK_CREATED,
                TeamBoardEventType.TASK_UPDATED,
                -> {
                    val task = decodeTask(event.payload) ?: continue
                    tasks[task.id] = task
                }
                TeamBoardEventType.MAIL_SENT -> {
                    val mail = decodeMail(event.payload) ?: continue
                    mails += mail
                }
                else -> Unit // 非本类型事件（未来新增）忽略：向后兼容旧读端
            }
        }
        return BoardRead(
            tasks = tasks.values.sortedBy { it.id },
            mails = mails,
            trailingPartialDropped = partialDropped,
        )
    }

    private fun decodeTask(payload: JsonObject): SharedTask? {
        val element = payload["task"] ?: return null
        return runCatching {
            json.decodeFromJsonElement(SharedTask.serializer(), element)
        }.getOrNull()
    }

    private fun decodeMail(payload: JsonObject): TeamMail? {
        val element = payload["mail"] ?: return null
        return runCatching {
            json.decodeFromJsonElement(TeamMail.serializer(), element)
        }.getOrNull()
    }
}
