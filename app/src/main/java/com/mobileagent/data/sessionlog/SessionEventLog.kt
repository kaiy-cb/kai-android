package com.mobileagent.data.sessionlog

import java.io.File
import java.io.FileOutputStream
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * KAI 会话事件日志（移植自 DeepSeek Harness `packages/session` 的「只追加事件日志」设计，MIT；
 * 见 `docs/DESIGN-SESSION-EVENT-LOG.md` 与 `THIRD_PARTY_NOTICES.md`）。
 *
 * 目的：给每个会话留一份**只追加、可回放、可版本迁移**的流水账。它当前是**旁路日志**：
 * Room 消息表仍是 UI/上下文的读模型，日志先只写不读，不会改变任何现有行为；
 * 后续步骤才会把「派生历史 / 崩溃恢复 / 格式迁移」切到日志上。
 *
 * 文件：`files/session-events/conv-<id>.jsonl`
 * - 第一行 header：`{"format":"kai-session-events","version":1,"conversationId":N,"createdAt":ms}`
 * - 之后每行一个事件：`{"v":1,"seq":1,"ts":ms,"type":"...","conversationId":N,"payload":{...}}`
 * - 追加写 + `fd.sync()`；崩溃留下的半截最后一行在读取时被忽略（不回滚已提交事件）。
 *
 * 纪律（S11）：**日志失败绝不能影响主流程**——写入异常被吞掉并只记日志；
 * 版本不兼容的文件只读不写，绝不猜测/覆盖。
 */

const val SESSION_EVENT_FORMAT = "kai-session-events"

/** 当前写入版本；改动字段语义时 +1，并补一条迁移说明（见 docs/DESIGN-SESSION-EVENT-LOG.md）。 */
const val SESSION_EVENT_VERSION = 1

/** 单个文本字段的落盘上限（超出截断并标记；日志是证据，不是备份）。 */
const val SESSION_EVENT_TEXT_CAP = 16_000

/** 事件类型常量（字符串稳定，便于跨版本回放）。 */
object SessionEventType {
    const val CONVERSATION_CREATED = "conversation_created"
    const val CONVERSATION_DELETED = "conversation_deleted"
    const val USER_MESSAGE = "user_message"
    const val ASSISTANT_MESSAGE = "assistant_message"
    const val TOOL_RESULT = "tool_result"
    const val IMAGE_MESSAGE = "image_message"
    const val ERROR_MESSAGE = "error_message"
    const val NOTICE_MESSAGE = "notice_message"
    const val SUMMARY = "summary"
    const val MESSAGES_DELETED = "messages_deleted"
    const val CONVERSATION_FORKED = "conversation_forked"

    /**
     * 送模型前的历史瘦身（工具结果剪枝 / 历史图片省略）实际发生过。
     *
     * 只影响这一次请求的上下文，**不改 Room 内容**；按"签名"去重（见
     * `ConversationRepository.markHistoryPruneSignature`），避免每一步 rebuild 都刷一条。
     */
    const val HISTORY_PRUNED = "history_pruned"
}

@Serializable
data class SessionLogHeader(
    val format: String,
    val version: Int,
    val conversationId: Long,
    val createdAt: Long,
)

@Serializable
data class SessionEventEnvelope(
    /** 事件格式版本（与 header 同代；未来版本拒绝读取）。 */
    @SerialName("v") val version: Int = SESSION_EVENT_VERSION,
    val seq: Long,
    val ts: Long,
    val type: String,
    val conversationId: Long,
    val payload: JsonObject = JsonObject(emptyMap()),
)

/** 读取结果：header 为 null = 文件不存在/空；incompatible = 版本或格式不认识（只读不写）。 */
data class SessionLogRead(
    val header: SessionLogHeader? = null,
    val events: List<SessionEventEnvelope> = emptyList(),
    /** 崩溃留下的半截最后一行已被忽略（已提交事件不受影响）。 */
    val trailingPartialDropped: Boolean = false,
    /** 版本/格式不兼容：不要读事件、不要追加（避免把新格式写进旧文件）。 */
    val incompatible: Boolean = false,
)

/** 截断超长文本（保留可读性 + 明确标记，不静默丢）。 */
fun clipEventText(text: String?): String? {
    if (text == null) return null
    if (text.length <= SESSION_EVENT_TEXT_CAP) return text
    return text.take(SESSION_EVENT_TEXT_CAP) + "…[truncated ${text.length - SESSION_EVENT_TEXT_CAP}]"
}

/**
 * 单会话事件日志的物理层：只负责文件、header、seq、追加与读取。
 * 线程安全：同一实例上的 append/read 串行（synchronized）。
 */
class SessionEventLog(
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
    private val headerChecked = HashSet<Long>()

    fun fileFor(conversationId: Long): File = File(dir, "conv-$conversationId.jsonl")

    /** 追加一条事件；返回是否成功（失败只记录下来，绝不抛给调用方）。 */
    fun append(conversationId: Long, type: String, payload: JsonObject = JsonObject(emptyMap())): Boolean =
        synchronized(lock) {
            runCatching {
                if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) return@synchronized false
                val file = fileFor(conversationId)
                // 崩溃留下的半截最后一行：先丢弃（截断到最后一个换行）再追加，
                // 否则新事件会拼到半截 JSON 后面，变成永久坏行。
                repairTrailingPartialLine(file)
                if (!ensureWritableHeader(conversationId, file)) return@synchronized false
                val seq = nextSeq(conversationId, file)
                val event = SessionEventEnvelope(
                    seq = seq,
                    ts = clock(),
                    type = type,
                    conversationId = conversationId,
                    payload = payload,
                )
                val line = json.encodeToString(SessionEventEnvelope.serializer(), event) + "\n"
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

    fun read(conversationId: Long): SessionLogRead = synchronized(lock) { readInternal(conversationId) }

    fun listConversationIds(): List<Long> = synchronized(lock) {
        dir.listFiles()
            ?.mapNotNull { f ->
                Regex("^conv-(\\d+)\\.jsonl$").find(f.name)?.groupValues?.getOrNull(1)?.toLongOrNull()
            }
            ?.sorted()
            .orEmpty()
    }

    // ---------- 内部 ----------

    /**
     * 丢弃崩溃留下的半截最后一行（文件不以换行结尾时，截断到最后一个换行）。
     * 已完整写入（以换行结尾）的事件绝不动。
     */
    private fun repairTrailingPartialLine(file: File) {
        if (!file.exists() || file.length() == 0L) return
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return
        if (bytes.isEmpty() || bytes.last() == '\n'.code.toByte()) return
        val lastNewline = bytes.indexOfLast { it == '\n'.code.toByte() }
        val keep = if (lastNewline >= 0) lastNewline + 1 else 0
        FileOutputStream(file, false).use { out ->
            out.write(bytes, 0, keep)
            out.flush()
            out.fd.sync()
        }
    }

    private fun ensureWritableHeader(conversationId: Long, file: File): Boolean {
        if (file.exists() && file.length() > 0) {
            if (conversationId in headerChecked) return true
            val result = readInternal(conversationId)
            if (result.incompatible) return false
            headerChecked += conversationId
            if (result.header == null) {
                // 有内容但 header 读不出（损坏）→ 不往里面写，避免污染证据
                return false
            }
            return true
        }
        val header = SessionLogHeader(
            format = SESSION_EVENT_FORMAT,
            version = SESSION_EVENT_VERSION,
            conversationId = conversationId,
            createdAt = clock(),
        )
        FileOutputStream(file, false).use { out ->
            out.write((json.encodeToString(SessionLogHeader.serializer(), header) + "\n").toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        headerChecked += conversationId
        lastSeq[conversationId] = 0L
        return true
    }

    private fun nextSeq(conversationId: Long, file: File): Long {
        lastSeq[conversationId]?.let { return it + 1 }
        val scanned = readInternal(conversationId).events.lastOrNull()?.seq ?: 0L
        lastSeq[conversationId] = scanned
        return scanned + 1
    }

    private fun readInternal(conversationId: Long): SessionLogRead {
        val file = fileFor(conversationId)
        if (!file.exists() || file.length() == 0L) return SessionLogRead()
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return SessionLogRead()
        val text = String(bytes, Charsets.UTF_8)
        val rawLines = text.split('\n')
        // text 以 "\n" 结尾时 split 会产生最后一个空串；记录"是否有半截尾巴"
        val endsWithNewline = text.endsWith('\n')
        val lines = if (endsWithNewline) rawLines.dropLast(1) else rawLines

        var header: SessionLogHeader? = null
        val events = ArrayList<SessionEventEnvelope>()
        var partialDropped = false

        for ((index, line) in lines.withIndex()) {
            if (line.isBlank()) continue
            val isLast = index == lines.lastIndex
            if (index == 0) {
                val decoded = runCatching { json.decodeFromString(SessionLogHeader.serializer(), line) }.getOrNull()
                    ?: return SessionLogRead(incompatible = true)
                if (decoded.format != SESSION_EVENT_FORMAT || decoded.version <= 0) {
                    return SessionLogRead(incompatible = true)
                }
                if (decoded.version > SESSION_EVENT_VERSION) {
                    return SessionLogRead(header = decoded, incompatible = true)
                }
                header = decoded
                continue
            }
            val decoded = runCatching { json.decodeFromString(SessionEventEnvelope.serializer(), line) }.getOrNull()
            if (decoded == null) {
                // 只有"最后一行且文件没有换行结尾"才算崩溃半截；中间坏行是文件损坏，忽略但继续
                if (isLast && !endsWithNewline) partialDropped = true
                continue
            }
            if (decoded.version > SESSION_EVENT_VERSION) {
                return SessionLogRead(header = header, incompatible = true)
            }
            events += decoded
        }
        return SessionLogRead(
            header = header,
            events = events,
            trailingPartialDropped = partialDropped,
        )
    }
}

/** 便捷 payload 构造（事件字段少而稳定，直接 buildJsonObject）。 */
object SessionEventPayload {
    fun message(
        messageId: Long,
        text: String?,
        extra: (kotlinx.serialization.json.JsonObjectBuilder.() -> Unit)? = null,
    ): JsonObject = buildJsonObject {
        put("messageId", messageId)
        text?.let { put("text", clipEventText(it)) }
        extra?.invoke(this)
    }
}
