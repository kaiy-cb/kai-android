package com.mobileagent.data.repo

import androidx.room.withTransaction
import com.mobileagent.agent.compaction.ImageOffload
import com.mobileagent.agent.compaction.ToolResultPruner
import com.mobileagent.data.db.AgentDatabase
import com.mobileagent.data.db.ConversationEntity
import com.mobileagent.data.db.MessageEntity
import com.mobileagent.data.db.MessageRole
import com.mobileagent.data.db.MessageRow
import com.mobileagent.data.db.QueuedMessageEntity
import com.mobileagent.data.sessionlog.SessionEventRecorder
import com.mobileagent.data.sessionlog.SessionEventType
import com.mobileagent.data.sessionlog.clipEventText
import com.mobileagent.llm.LlmMessage
import com.mobileagent.llm.LlmToolCall
import com.mobileagent.llm.Role
import com.mobileagent.perception.ScreenshotPayload
import com.mobileagent.util.TokenEstimator
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// ---------- 送模型前瘦身（P0.2 接线，2026-11-07）----------
// 这些是**上下文预算**参数（只影响发给模型的历史，不改 DB），写成 internal const 便于单测直接引用，
// 避免测试与实现各写一份魔数后悄悄漂移。

/** 历史里单条工具结果的字符预算（Unicode 码点；超出则头/尾保留 + 中间标记）。 */
internal const val HISTORY_TOOL_RESULT_BUDGET_CHARS = ToolResultPruner.DEFAULT_BUDGET_CHARS

/**
 * 最近这么多条消息属于"当前活跃步骤"，里面的工具结果**不剪枝**。
 *
 * 为什么按"消息条数"而不是"工具调用条数"：模型正在看的是最近几步的完整输出，
 * 剪掉它刚拿到的结果会直接破坏当前推理。
 */
internal const val HISTORY_KEEP_RECENT_MESSAGES = 8

/** 发给模型的历史里最多保留的 base64 图片张数（每张约 1000+ token）。 */
internal const val HISTORY_MAX_IMAGES = 4

/** 最近这么多条**带图消息**里的图片永不省略（用户刚发的图必须能看见）。 */
internal const val HISTORY_IMAGE_KEEP_LAST_MESSAGES = 3

data class LlmHistory(
    val messages: List<LlmMessage>,
    /** 因窗口裁剪而被省略的历史消息条数（**不含**已被摘要覆盖的条数） */
    val droppedCount: Int,
    /**
     * 已被会话摘要覆盖（不再逐条发送）的条数。
     *
     * 2026-11-04 修复：以前把摘要覆盖的条数也算进 droppedCount，导致会话压缩过一次后
     * 每轮开局都误判"历史被裁剪"→ 反复预压缩/重写摘要。统计口径拆开后，
     * 预压缩只看真正的窗口裁剪。
     */
    val summarizedCount: Int = 0,
    /**
     * 这次装配为"送模型"剪枝掉的工具结果条数（**DB 内容未改**，见 [HISTORY_TOOL_RESULT_BUDGET_CHARS]）。
     *
     * 默认 0 的 additive 字段：老调用方/老数据不受影响。
     */
    val prunedToolResults: Int = 0,
    /** 这次装配因剪枝减少的 Unicode 码点数（与 [prunedToolResults] 配套记账）。 */
    val prunedChars: Int = 0,
    /** 这次装配省略掉的历史图片张数（最近消息的图与后注入的最近截图不参与省略）。 */
    val offloadedImages: Int = 0,
)

/** 上次请求真实用量的快照（见 [ConversationRepository.promptUsageSnapshot]）。 */
data class PromptUsageSnapshot(
    /** 最近一次真实请求的 promptTokens（原样返回；可能已被压缩作废） */
    val lastPromptTokens: Int?,
    /** 这条用量记录早于最近一次压缩 → 已不代表当前上下文 */
    val staleAfterCompaction: Boolean,
)

/**
 * 拆分历史统计口径（纯函数，可单测）：窗口裁剪数 vs 摘要覆盖数。
 *
 * @param totalMessages `all.size`（含摘要覆盖的消息）
 * @param afterSummary `afterSummary.size`（摘要之后保留的候选消息）
 * @param windowed `windowed.size`（按窗口预算保留的消息）
 * @param orphanStart 开头被清掉的孤儿 tool 消息条数
 */
internal fun splitHistoryCounts(
    totalMessages: Int,
    afterSummary: Int,
    windowed: Int,
    orphanStart: Int,
): Pair<Int, Int> {
    val windowDropped = (afterSummary - windowed).coerceAtLeast(0) + orphanStart
    val summarized = (totalMessages - afterSummary).coerceAtLeast(0)
    return windowDropped to summarized
}

/**
 * 排队消息的持久化形态（P1-9）。
 *
 * 与 agent 层的 QueuedMessage 解耦：仓储不反向依赖 agent 包（agent 已经依赖仓储了），
 * 转换函数放在 RunCoordinator 里，两边各三行。
 */
data class QueuedItem(
    val text: String,
    val images: List<String> = emptyList(),
    val files: List<FileAttachment> = emptyList(),
)

@Singleton
class ConversationRepository @Inject constructor(
    private val db: AgentDatabase,
    private val json: Json,
    private val defaultModelKey: DefaultModelKeyProvider,
    private val defaultAgentLevel: DefaultAgentLevelProvider,
    /**
     * 会话事件日志（旁路、只追加）。默认 disabled 便于单测直接 new；
     * App 内由 Hilt 注入真实实现（见 AppModule.provideSessionEventRecorder）。
     */
    private val sessionEvents: SessionEventRecorder = SessionEventRecorder.disabled(),
) {

    private val toolCallListSerializer = ListSerializer(LlmToolCall.serializer())

    /**
     * 记一条会话事件到旁路日志（非挂起、不阻塞、不抛异常）。
     *
     * 纪律（S11）：旁路日志失败绝不能影响主流程——Room 才是当前唯一读模型；
     * 日志用于后续「派生历史 / 崩溃恢复 / 格式迁移」。设计见 docs/DESIGN-SESSION-EVENT-LOG.md。
     */
    private fun logEvent(
        conversationId: Long,
        type: String,
        build: JsonObjectBuilder.() -> Unit = {},
    ) {
        sessionEvents.record(conversationId, type, buildJsonObject(build))
    }

    companion object {
        const val DEFAULT_TITLE = "新对话"
        private const val AUTO_TITLE_MAX = 18

        /** 命中词前后各留一点上下文，压成一行给列表展示（会话全文搜索用）。 */
        fun snippetAround(content: String, query: String, maxChars: Int = 48): String {
            if (content.isBlank()) return ""
            val idx = content.indexOf(query, ignoreCase = true)
            if (idx < 0) return content.replace('\n', ' ').trim().take(maxChars)
            val start = (idx - 16).coerceAtLeast(0)
            val end = (idx + query.length + 24).coerceAtMost(content.length)
            val raw = content.substring(start, end).replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
            return (if (start > 0) "…" else "") + raw.take(maxChars) + (if (end < content.length) "…" else "")
        }

        /**
         * 自动标题（纯函数，可单测）：压缩空白；超长时按字符截断并**显式加省略号**。
         *
         * 之前是直接 take(18) 硬切（"list files in /sdc"），列表里看起来像残缺的 bug。
         */
        fun buildAutoTitle(firstText: String): String {
            val normalized = firstText.replace(Regex("\\s+"), " ").trim()
            if (normalized.isEmpty()) return ""
            return if (normalized.length > AUTO_TITLE_MAX) {
                normalized.take(AUTO_TITLE_MAX).trimEnd() + "…"
            } else {
                normalized
            }
        }

        private val sanitizeJson = Json { ignoreUnknownKeys = true }
        private val staticToolCallSerializer = ListSerializer(LlmToolCall.serializer())

        /**
         * 进程内去重：同一会话、同一"剪枝签名"只记一条 [SessionEventType.HISTORY_PRUNED]。
         *
         * 为什么需要：`AgentLoop.rebuildMessages` 每一步都会重新装配历史，同一段历史的剪枝
         * 统计完全一样；不去重会把会话日志刷成每步一条的噪声（日志是证据，不是流水账）。
         * 进程内足够——进程重启后重记一条无害，反而能证明"新进程确实重新装配过"。
         */
        private val lastHistoryPruneSignatures = ConcurrentHashMap<Long, String>()

        /**
         * 记录本次剪枝签名并判断是否相对上次变化。
         * @return true = 签名变了（值得记一条事件）；false = 与上次相同（跳过）。
         */
        internal fun markHistoryPruneSignature(conversationId: Long, signature: String): Boolean =
            lastHistoryPruneSignatures.put(conversationId, signature) != signature

        /**
         * 清洗工具调用配对（纯函数，可单测）：
         * - assistant 带 tool_calls 时，必须有覆盖全部 call id 的 tool 结果，否则整组丢弃；
         * - 截图/本地提示可插在工具结果之间，完整结果归拢到调用消息之后；
         * - 普通用户/助手消息是边界，不跨对话消息寻找工具结果；
         * - 前面没有配对 assistant 的孤儿 tool 消息直接丢弃。
         */
        fun sanitizeToolPairing(messages: List<MessageEntity>): List<MessageEntity> {
            val out = ArrayList<MessageEntity>(messages.size)
            var i = 0
            while (i < messages.size) {
                val m = messages[i]
                when (m.role) {
                    MessageRole.ASSISTANT -> {
                        val calls = parseStaticToolCalls(m)
                        if (calls.isEmpty()) {
                            out.add(m)
                            i++
                        } else {
                            var j = i + 1
                            val needed = calls.map { it.id }.toSet()
                            val tools = LinkedHashMap<String, MessageEntity>()
                            val localMessages = ArrayList<MessageEntity>()
                            while (j < messages.size) {
                                val next = messages[j]
                                when {
                                    next.role == MessageRole.TOOL -> {
                                        val callId = next.toolCallId
                                        if (callId != null && callId in needed && callId !in tools) {
                                            tools[callId] = next
                                        }
                                    }
                                    isLocalOnlyMessage(next) -> localMessages.add(next)
                                    else -> break
                                }
                                j++
                            }
                            if (tools.keys.containsAll(needed)) {
                                out.add(m)
                                out.addAll(needed.map { tools.getValue(it) })
                            }
                            // 本地截图/提示仍需保留给界面与分叉，即使该工具组不完整。
                            out.addAll(localMessages)
                            // 不完整 → 整组丢弃（这一轮工具调用没跑完，模型重来）
                            i = j
                        }
                    }

                    MessageRole.TOOL -> i++ // 孤儿 tool：丢弃

                    else -> {
                        out.add(m)
                        i++
                    }
                }
            }
            return out
        }

        private fun isLocalOnlyMessage(entity: MessageEntity): Boolean =
            entity.role == MessageRole.NOTICE || entity.role == MessageRole.ERROR ||
                (entity.role == MessageRole.ASSISTANT && entity.content.isBlank() &&
                    parseStaticToolCalls(entity).isEmpty() &&
                    MessageAttachments.imagePaths(entity.attachmentsJson).isNotEmpty() &&
                    MessageAttachments.parseFiles(entity.attachmentsJson).isEmpty() &&
                    MessageAttachments.parseImages(entity.attachmentsJson).isEmpty())

        private fun parseStaticToolCalls(entity: MessageEntity): List<LlmToolCall> {
            val raw = entity.toolCallsJson ?: return emptyList()
            return runCatching { sanitizeJson.decodeFromString(staticToolCallSerializer, raw) }
                .getOrDefault(emptyList())
        }
    }

    // ---------- 会话 ----------

    fun conversations(): Flow<List<ConversationEntity>> = db.conversationDao().observeAll()

    suspend fun listConversations(): List<ConversationEntity> = db.conversationDao().listAll()

    suspend fun getConversation(id: Long): ConversationEntity? = db.conversationDao().getById(id)

    suspend fun createConversation(title: String = DEFAULT_TITLE, workspacePath: String? = null): Long {
        val now = System.currentTimeMillis()
        // 新话题在**创建这一刻**记下全局默认模型（话题级模型隔离）。
        // 统一放在仓储这层：聊天页、会话列表、删除后自动新建、清空后新建、云端恢复、
        // 启动兜底都走这里，避免某个入口忘了写（真机漏过「会话列表新建」这个入口）。
        // 读设置失败不阻塞建会话：留空，打开话题时的 applyConversationModel 会补写。
        val modelOverride = runCatching { defaultModelKey.current() }.getOrNull()
        // 话题级执行深度：创建那一刻继承全局默认；之后该话题单独改，不影响其他话题。
        // 2026-11-08 发布前验收修复：**逆向档不能从全局默认继承**——它涉及《逆向模式使用须知》，
        // 必须由用户在具体话题里显式选择并确认；继承到逆向等于静默绕过免责声明。
        val agentLevel = runCatching {
            defaultAgentLevel.current()?.let { levelId ->
                if (levelId == com.mobileagent.agent.AgentLevel.REVERSE.id) {
                    com.mobileagent.agent.AgentLevel.AUTO.id
                } else {
                    levelId
                }
            }
        }.getOrNull()
        val id = db.conversationDao().insert(
            ConversationEntity(
                title = title,
                createdAt = now,
                updatedAt = now,
                workspacePath = workspacePath?.trim()?.takeIf { it.isNotBlank() },
                modelOverride = modelOverride,
                agentLevel = agentLevel,
            ),
        )
        logEvent(id, SessionEventType.CONVERSATION_CREATED) {
            put("title", title)
            modelOverride?.let { put("modelKey", it) }
            workspacePath?.trim()?.takeIf { it.isNotBlank() }?.let { put("workspacePath", it) }
        }
        return id
    }

    suspend fun setWorkspace(id: Long, path: String?) {
        db.conversationDao().updateWorkspace(id, path?.trim()?.takeIf { it.isNotBlank() })
    }

    suspend fun setMode(id: Long, mode: String) {
        db.conversationDao().updateMode(id, mode)
    }

    /** 话题级模型选择（"providerId::modelId"）；null = 清除、跟随全局。 */
    suspend fun setModelOverride(id: Long, value: String?) {
        db.conversationDao().updateModelOverride(id, value)
    }

    /** 话题级执行深度（AgentLevel.id）；只改这个话题，其他话题不受影响。 */
    suspend fun setAgentLevel(id: Long, value: String) {
        db.conversationDao().updateAgentLevel(id, value)
    }

    /** 老会话没有模型记录时，用当前全局默认补齐（App 启动时跑一次，只补空的）。 */
    suspend fun backfillModelOverrides(value: String) {
        db.conversationDao().backfillModelOverride(value)
    }

    // ---------- 排队消息（P1-9：防进程死亡丢失）----------

    /**
     * 整体重写某个会话的排队消息。
     *
     * 内存队列（RunCoordinator）是工作副本，这里每次增删后全量重写——
     * 队列只有几条，全量重写最简单，也**不会有幂等/顺序同步的坑**。
     */
    suspend fun saveQueued(conversationId: Long, items: List<QueuedItem>) = db.withTransaction {
        db.queuedMessageDao().deleteAll(conversationId)
        val now = System.currentTimeMillis()
        items.forEachIndexed { index, item ->
            db.queuedMessageDao().insert(
                QueuedMessageEntity(
                    conversationId = conversationId,
                    text = item.text,
                    attachmentsJson = MessageAttachments.encode(item.images, item.files),
                    // 同批写入用递增时间戳，保证恢复时顺序与入队顺序一致（ORDER BY id 已够，双保险）
                    createdAt = now + index,
                ),
            )
        }
    }

    /** Queue → history is one commit: a killed process sees the source or its message. */
    suspend fun acceptQueued(
        conversationId: Long,
        item: QueuedItem,
        remaining: List<QueuedItem>,
    ): Long = db.withTransaction {
        check(db.conversationDao().getById(conversationId) != null) { "Conversation was deleted" }
        val messageId = addUserMessage(conversationId, item.text, item.images, item.files)
        saveQueued(conversationId, remaining)
        messageId
    }

    suspend fun listQueued(conversationId: Long): List<QueuedItem> =
        db.queuedMessageDao().list(conversationId).map { it.toQueuedItem() }

    /** 全部会话的排队消息（App 重启时恢复进内存队列）。 */
    suspend fun listAllQueued(): Map<Long, List<QueuedItem>> =
        db.queuedMessageDao().listAll()
            .groupBy { it.conversationId }
            .mapValues { (_, rows) -> rows.map { it.toQueuedItem() } }

    suspend fun clearQueued(conversationId: Long) = db.queuedMessageDao().deleteAll(conversationId)

    private fun QueuedMessageEntity.toQueuedItem() = QueuedItem(
        text = text,
        images = MessageAttachments.parseImages(attachmentsJson),
        files = MessageAttachments.parseFiles(attachmentsJson),
    )

    /** 返回一个可用的会话 id：优先 [preferredId]，其次最近有内容的会话，再次最近会话，都没有则新建。 */
    suspend fun ensureConversation(preferredId: Long?): Long {
        if (preferredId != null && db.conversationDao().getById(preferredId) != null) return preferredId
        db.conversationDao().latestNonEmpty()?.let { return it.id }
        db.conversationDao().latest()?.let { return it.id }
        return createConversation()
    }

    suspend fun renameConversation(id: Long, title: String) {
        db.conversationDao().updateTitle(id, title.trim().ifBlank { DEFAULT_TITLE })
    }

    suspend fun deleteConversation(id: Long) {
        db.messageDao().deleteAll(id)
        db.queuedMessageDao().deleteAll(id)
        db.conversationDao().delete(id)
        // 墓碑事件：回放时知道这个会话被删除过（v1 不删日志文件本身，便于复盘/审计）
        logEvent(id, SessionEventType.CONVERSATION_DELETED)
    }

    /** A remote tombstone cannot delete content edited after the last successful sync. */
    suspend fun deleteSyncedConversationIfUnchanged(id: Long, expectedHash: String?): Boolean = db.withTransaction {
        val conversation = db.conversationDao().getById(id) ?: return@withTransaction true
        val messages = db.messageDao().list(id)
        if (messages.isNotEmpty() && (expectedHash == null ||
                CloudSyncRules.conversationHash(conversation.title, messages) != expectedHash)) {
            return@withTransaction false
        }
        deleteConversation(id)
        true
    }

    /** 一键清空全部历史对话（功能 6），返回删除的会话数。 */
    suspend fun deleteAllConversations(): Int {
        val count = db.conversationDao().listAll().size
        db.messageDao().deleteAllMessages()
        db.queuedMessageDao().deleteAllQueued()
        db.conversationDao().deleteAll()
        return count
    }

    /**
     * 分叉会话：把 [sourceId] 的全部消息（工具调用配对清洗后）复制到一个新会话，
     * 标题加「分支 ·」前缀，工作区/模式继承。返回新会话 id。
     */
    suspend fun forkConversation(sourceId: Long): Long {
        val conv = db.conversationDao().getById(sourceId)
            ?: throw IllegalStateException("源会话不存在")
        val now = System.currentTimeMillis()
        val newId = db.conversationDao().insert(
            ConversationEntity(
                title = "分支 · ${conv.title.take(12)}",
                createdAt = now,
                updatedAt = now,
                workspacePath = conv.workspacePath,
                mode = conv.mode,
            ),
        )
        val msgs = sanitizeToolPairing(db.messageDao().list(sourceId))
        for (m in msgs) {
            db.messageDao().insert(m.copy(id = 0, conversationId = newId))
        }
        // v1 只记录"从哪个会话分叉 + 复制了多少条"，不逐条重放复制出来的消息；
        // 需要逐条事件时在后续版本把复制循环改成逐条记录（见 docs/DESIGN-SESSION-EVENT-LOG.md 限制）。
        logEvent(newId, SessionEventType.CONVERSATION_FORKED) {
            put("sourceId", sourceId)
            put("messageCount", msgs.size)
        }
        return newId
    }

    suspend fun saveSummary(id: Long, summary: String, upToMessageId: Long) {
        db.conversationDao().updateSummary(id, summary, upToMessageId)
        logEvent(id, SessionEventType.SUMMARY) {
            put("upToMessageId", upToMessageId)
            put("summary", clipEventText(summary))
        }
    }

    suspend fun clearSummary(id: Long) {
        db.conversationDao().updateSummary(id, "", 0)
    }

    // ---------- 消息 ----------

    fun messages(conversationId: Long): Flow<List<MessageEntity>> =
        db.messageDao().observe(conversationId)

    /**
     * 聊天页消息流（P0-8 轻量投影）：不 SELECT thinking 正文，只带 `thinkingLength`。
     * 上下文构建仍走 [messages]（整行实体，见 [toLlmMessages]）。
     */
    fun messageRows(conversationId: Long): Flow<List<MessageRow>> =
        db.messageDao().observeRows(conversationId)

    /** 历史消息展开思考卡时按 id 懒加载思考链正文（只读 thinking 一列）。 */
    suspend fun thinkingOf(messageId: Long): String? = db.messageDao().thinkingOf(messageId)

    /** 会话列表的"最后一条消息"预览（一条 SQL 取全部；供列表秒开）。 */
    fun lastMessagePreviews(): kotlinx.coroutines.flow.Flow<Map<Long, String>> =
        db.messageDao().observeLastMessages().map { rows ->
            rows.mapNotNull { row ->
                val preview = conversationPreview(row.role, row.content)
                if (preview.isBlank()) null else row.conversationId to preview
            }.toMap()
        }

    /**
     * 会话全文搜索：返回 conversationId -> 命中片段（每个会话取最近一条命中）。
     * 之前只搜标题 + 最后一条预览，用户记得"聊过某句话"但标题/预览里没有时搜不到。
     */
    suspend fun searchMessageSnippets(query: String): Map<Long, String> {
        val q = query.trim()
        if (q.isBlank()) return emptyMap()
        val rows = db.messageDao().searchMessages(q)
        val out = LinkedHashMap<Long, String>()
        for (row in rows) {
            if (out.containsKey(row.conversationId)) continue
            out[row.conversationId] = snippetAround(row.content, q)
        }
        return out
    }

    suspend fun listMessages(conversationId: Long): List<MessageEntity> =
        db.messageDao().list(conversationId)

    /** 云恢复专用的一条消息（id 重排、时间保留）。 */
    data class ImportedMessage(
        val role: String,
        val content: String,
        val createdAt: Long,
        val toolCallsJson: String? = null,
        val toolCallId: String? = null,
        val toolName: String? = null,
        val toolOk: Boolean? = null,
        val elapsedMs: Long? = null,
        val promptTokens: Int? = null,
        val completionTokens: Int? = null,
        val cachedTokens: Int? = null,
        val modelId: String? = null,
        val thinking: String? = null,
        val attachmentsJson: String? = null,
    )

    /**
     * 云恢复：把云端消息按原顺序批量落库（id 自增重排、createdAt 保留）。
     * 与正常 addXxx 不同——不触发自动标题、不跑回调，只做纯落库
     * （幂等由调用方保证：只在本地会话还没有任何消息时调用）。
     */
    suspend fun importMessages(
        conversationId: Long,
        items: List<ImportedMessage>,
        expectedExistingHash: String? = null,
        title: String? = null,
    ): Int = db.withTransaction {
        if (items.isEmpty()) return@withTransaction 0
        val dao = db.messageDao()
        val conversation = db.conversationDao().getById(conversationId) ?: return@withTransaction 0
        val existing = dao.list(conversationId)
        if (expectedExistingHash == null) {
            if (existing.isNotEmpty()) return@withTransaction 0
        } else if (CloudSyncRules.conversationHash(conversation.title, existing) != expectedExistingHash) {
            // A user or running agent changed this conversation after pull.
            // Leave it untouched; the next sync will preserve the conflict.
            return@withTransaction 0
        }
        dao.deleteAll(conversationId)
        items.forEach { m ->
            dao.insert(
                MessageEntity(
                    conversationId = conversationId,
                    role = m.role.ifBlank { "user" },
                    content = m.content,
                    createdAt = m.createdAt,
                    toolCallsJson = m.toolCallsJson,
                    toolCallId = m.toolCallId,
                    toolName = m.toolName,
                    toolOk = m.toolOk,
                    elapsedMs = m.elapsedMs,
                    promptTokens = m.promptTokens,
                    completionTokens = m.completionTokens,
                    cachedTokens = m.cachedTokens,
                    modelId = m.modelId,
                    thinking = m.thinking,
                    attachmentsJson = m.attachmentsJson,
                ),
            )
        }
        title?.let { db.conversationDao().updateTitle(conversationId, it) }
        db.conversationDao().touch(conversationId, System.currentTimeMillis())
        items.size
    }

    suspend fun messagesUpTo(conversationId: Long, upToId: Long): List<MessageEntity> =
        db.messageDao().listUpTo(conversationId, upToId)

    suspend fun countMessages(conversationId: Long): Int = db.messageDao().count(conversationId)

    suspend fun lastMessageId(conversationId: Long): Long = db.messageDao().lastMessageId(conversationId)

    suspend fun lastPromptTokens(conversationId: Long): Int? =
        db.messageDao().lastPromptTokens(conversationId)

    /**
     * 上次请求真实用量的**快照**（界面圆环与压缩判断共用的唯一数据源）。
     *
     * 关键：压缩会把历史换成摘要 + 一小段尾窗，上下文体积显著变小；而 `promptTokens`
     * 记录在压缩**之前**的那条 assistant 消息上，它已经不代表当前上下文。
     * 如果继续拿它显示/判断，就会出现用户反馈的两个问题：
     *  - 「压缩完占用还是 100%」（旧值一直压着，圆环不降）；
     *  - 「旧话题已经 80% 却不压缩」（旧值早已过时，实际上下文很小）。
     *
     * @param lastPromptTokens 最近一次真实请求的 promptTokens（原样，可能已经过时）
     * @param staleAfterCompaction 这条用量记录早于最近一次压缩 → 已不能代表当前上下文
     */
    suspend fun promptUsageSnapshot(conversationId: Long): PromptUsageSnapshot {
        val tokens = db.messageDao().lastPromptTokens(conversationId)
            ?: return PromptUsageSnapshot(null, staleAfterCompaction = false)
        val usageMessageId = db.messageDao().lastPromptTokensMessageId(conversationId)
        val lastCompactionMessageId = db.messageDao().lastNoticeIdWithPrefix(
            conversationId,
            com.mobileagent.agent.CompactionNotice.PREFIX,
        )
        return PromptUsageSnapshot(
            lastPromptTokens = tokens,
            staleAfterCompaction = ContextUsageFreshness.isStale(
                lastUsageMessageId = usageMessageId,
                lastCompactionMessageId = lastCompactionMessageId,
            ),
        )
    }

    /** 仍然代表当前上下文的「上次请求实际用量」；压缩之后返回 null（防止拿旧值判断/显示）。 */
    suspend fun freshLastPromptTokens(conversationId: Long): Int? =
        promptUsageSnapshot(conversationId).let { usage ->
            if (usage.staleAfterCompaction) null else usage.lastPromptTokens
        }

    suspend fun addUserMessage(
        conversationId: Long,
        text: String,
        imagesBase64: List<String> = emptyList(),
        files: List<FileAttachment> = emptyList(),
    ): Long {
        val now = System.currentTimeMillis()
        val id = db.messageDao().insert(
            MessageEntity(
                conversationId = conversationId,
                role = MessageRole.USER,
                content = text,
                attachmentsJson = MessageAttachments.encode(imagesBase64, files),
                createdAt = now,
            ),
        )
        db.conversationDao().touch(conversationId, now)
        autoTitleIfNeeded(conversationId, text)
        logEvent(conversationId, SessionEventType.USER_MESSAGE) {
            put("messageId", id)
            put("text", clipEventText(text))
            put("imageCount", imagesBase64.size)
            put("fileCount", files.size)
        }
        return id
    }

    /** 解析消息上**可发给模型的图片 base64**（路径会被自动排除，见 MessageAttachments.parseImages）。 */
    fun parseImages(entity: MessageEntity): List<String> =
        MessageAttachments.parseImages(entity.attachmentsJson)

    /** 解析消息里的**图片文件路径**（工具截图）：给界面展示用，不进模型上下文。 */
    fun parseImagePaths(entity: MessageEntity): List<String> =
        MessageAttachments.imagePaths(entity.attachmentsJson)

    /** 解析消息上的文件附件（对象元素）。 */
    fun parseFiles(entity: MessageEntity): List<FileAttachment> =
        MessageAttachments.parseFiles(entity.attachmentsJson)

    // ---------- 轻量投影 MessageRow 的重载（聊天页渲染不读整行实体） ----------

    fun parseImages(row: MessageRow): List<String> = MessageAttachments.parseImages(row)

    fun parseImagePaths(row: MessageRow): List<String> = MessageAttachments.imagePaths(row)

    fun parseFiles(row: MessageRow): List<FileAttachment> = MessageAttachments.parseFiles(row)

    /** 会话还是默认名时，用第一条用户消息做标题。 */
    private suspend fun autoTitleIfNeeded(conversationId: Long, firstText: String) {
        val conv = db.conversationDao().getById(conversationId) ?: return
        if (conv.title != DEFAULT_TITLE) return
        val title = buildAutoTitle(firstText)
        if (title.isNotBlank()) db.conversationDao().updateTitle(conversationId, title)
    }

    suspend fun addAssistantMessage(
        conversationId: Long,
        text: String,
        toolCalls: List<LlmToolCall>,
        promptTokens: Int? = null,
        completionTokens: Int? = null,
        thinking: String? = null,
        cachedTokens: Int? = null,
        modelId: String? = null,
        /**
         * 协议私有状态（Currently Anthropic thinking 块，JSON 数组字符串）：
         * 开思考 + 工具回环时必须原样回传下一轮，否则官方 400。
         */
        providerState: String? = null,
        /**
         * 这一步的 LLM 生成耗时（毫秒）。
         *
         * 复用消息表既有的 elapsedMs 列（工具消息存的是工具执行耗时）——
         * 会话里「这条回答花了多久」与工具卡上的耗时是同一个语义槽位，不需要新列。
         */
        elapsedMs: Long? = null,
    ): Long {
        val id = db.messageDao().insert(
            MessageEntity(
                conversationId = conversationId,
                role = MessageRole.ASSISTANT,
                // 落库前脱敏：模型可能在回复/参数里回显 Key、密码、Bearer Token。
                // 只影响持久化；当轮内存上下文保留原文，模型不会看不懂自己刚做的事。
                content = com.mobileagent.util.SensitiveRedactor.redact(text).orEmpty(),
                toolCallsJson = if (toolCalls.isEmpty()) null else json.encodeToString(
                    toolCallListSerializer,
                    toolCalls.map { call ->
                        call.copy(
                            arguments = com.mobileagent.util.SensitiveRedactor.redactArguments(call.arguments),
                        )
                    },
                ),
                promptTokens = promptTokens,
                completionTokens = completionTokens,
                thinking = com.mobileagent.util.SensitiveRedactor.redact(thinking),
                // 协议状态必须原样保存（含 signature），不能脱敏/改写，否则回放会 400
                providerStateJson = providerState,
                cachedTokens = cachedTokens,
                modelId = modelId,
                elapsedMs = elapsedMs,
                createdAt = System.currentTimeMillis(),
            ),
        )
        logEvent(conversationId, SessionEventType.ASSISTANT_MESSAGE) {
            put("messageId", id)
            put("text", clipEventText(text))
            put("toolCallCount", toolCalls.size)
            modelId?.let { put("modelId", it) }
            promptTokens?.let { put("promptTokens", it) }
            completionTokens?.let { put("completionTokens", it) }
            cachedTokens?.let { put("cachedTokens", it) }
            elapsedMs?.let { put("elapsedMs", it) }
        }
        return id
    }

    /**
     * 记一条"只有图片"的消息（工具截图）：展示给用户看，**不进模型上下文**。
     *
     * 为什么单独一条而不是塞进助手消息：截图是**证据**，用户要能单独看到它、
     * 而不是混在回复正文里；而且它不进上下文（同一张图反复回灌会白烧 token）。
     */
    suspend fun addImageMessage(conversationId: Long, pngPath: String, caption: String? = null): Long {
        val id = db.messageDao().insert(
            MessageEntity(
                conversationId = conversationId,
                role = MessageRole.ASSISTANT,
                content = "",
                attachmentsJson = MessageAttachments.encode(listOf(pngPath), emptyList()),
                thinking = caption,
                createdAt = System.currentTimeMillis(),
            ),
        )
        logEvent(conversationId, SessionEventType.IMAGE_MESSAGE) {
            put("messageId", id)
            put("path", clipEventText(pngPath))
            caption?.let { put("caption", clipEventText(it)) }
        }
        return id
    }

    suspend fun addToolMessage(
        conversationId: Long,
        callId: String,
        toolName: String,
        ok: Boolean,
        content: String,
        elapsedMs: Long,
    ): Long {
        val id = db.messageDao().insert(
            MessageEntity(
                conversationId = conversationId,
                role = MessageRole.TOOL,
                // 工具输出同样脱敏后再落库（cat .env / env / 认证头都可能带凭据）
                content = com.mobileagent.util.SensitiveRedactor.redactOutput(content),
                toolCallId = callId,
                toolName = toolName,
                toolOk = ok,
                elapsedMs = elapsedMs,
                createdAt = System.currentTimeMillis(),
            ),
        )
        logEvent(conversationId, SessionEventType.TOOL_RESULT) {
            put("messageId", id)
            put("callId", callId)
            put("toolName", toolName)
            put("ok", ok)
            put("elapsedMs", elapsedMs)
            // 日志是证据：保留（截断后的）工具输出，便于回放/复盘
            put("output", clipEventText(content))
        }
        return id
    }

    suspend fun addErrorMessage(conversationId: Long, text: String): Long {
        val id = db.messageDao().insert(
            MessageEntity(
                conversationId = conversationId,
                role = MessageRole.ERROR,
                // R4-P1 兜底脱敏：结构化失败总结可能夹着供应商原始异常（含 sk-/Bearer），
                // 与 assistant/tool 消息同一道过滤器；已脱敏占位串幂等，不会被二次改写。
                content = com.mobileagent.util.SensitiveRedactor.redact(text).orEmpty(),
                createdAt = System.currentTimeMillis(),
            ),
        )
        logEvent(conversationId, SessionEventType.ERROR_MESSAGE) {
            put("messageId", id)
            put("text", clipEventText(text))
        }
        return id
    }

    /** 本地提示（如「历史已压缩」分割线），展示给用户但不进入模型上下文。 */
    suspend fun addNoticeMessage(conversationId: Long, text: String): Long {
        val id = db.messageDao().insert(
            MessageEntity(
                conversationId = conversationId,
                role = MessageRole.NOTICE,
                content = text,
                createdAt = System.currentTimeMillis(),
            ),
        )
        logEvent(conversationId, SessionEventType.NOTICE_MESSAGE) {
            put("messageId", id)
            put("text", clipEventText(text))
        }
        return id
    }

    suspend fun clearAll(conversationId: Long) = db.messageDao().deleteAll(conversationId)

    /** 回退：删除该消息及其之后的全部消息（用于「编辑重发」）。 */
    suspend fun deleteFrom(conversationId: Long, messageId: Long) {
        db.messageDao().deleteFrom(conversationId, messageId)
        invalidateSummaryIfCovered(conversationId, messageId)
        logEvent(conversationId, SessionEventType.MESSAGES_DELETED) {
            put("reason", "from")
            put("fromMessageId", messageId)
        }
    }

    /** 多选删除消息（调用方负责先停止正在跑的任务）。 */
    suspend fun deleteMessagesByIds(conversationId: Long, ids: List<Long>) {
        if (ids.isEmpty()) return
        db.messageDao().deleteByIds(conversationId, ids)
        ids.minOrNull()?.let { invalidateSummaryIfCovered(conversationId, it) }
        logEvent(conversationId, SessionEventType.MESSAGES_DELETED) {
            put("reason", "ids")
            put("ids", JsonArray(ids.map { JsonPrimitive(it) }))
        }
    }

    /** 某条消息之后还有多少条（编辑重发确认框用真实 DB 条数，不用展示条目数）。 */
    suspend fun countMessagesAfter(conversationId: Long, messageId: Long): Int =
        db.messageDao().list(conversationId).count { it.id > messageId }

    /**
     * R4-P1：删除范围覆盖了压缩摘要（被删消息 id ≤ summaryUpToMessageId）时，清空摘要并提示。
     *
     * 为什么：摘要会作为 SYSTEM 提示注入模型上下文；不清的话，用户明确删掉的内容仍会被
     * 发送给模型（模型"记得"已删内容，隐私与正确性都受损）。
     * @return 是否真的清了摘要（调用方可据此提示）
     */
    suspend fun invalidateSummaryIfCovered(conversationId: Long, firstDeletedMessageId: Long): Boolean {
        val conv = getConversation(conversationId) ?: return false
        if (conv.summary.isNullOrBlank()) return false
        if (!SummaryInvalidation.shouldClear(conv.summaryUpToMessageId, firstDeletedMessageId)) return false
        clearSummary(conversationId)
        addNoticeMessage(conversationId, "消息删除范围覆盖了压缩摘要，旧摘要已失效（下次需要时重新压缩）")
        return true
    }

    fun parseToolCalls(entity: MessageEntity): List<LlmToolCall> {
        val raw = entity.toolCallsJson ?: return emptyList()
        return runCatching { json.decodeFromString(toolCallListSerializer, raw) }.getOrDefault(emptyList())
    }

    /** 聊天页轻量投影版本（字段口径与 [parseToolCalls] 完全一致）。 */
    fun parseToolCalls(row: MessageRow): List<LlmToolCall> {
        val raw = row.toolCallsJson ?: return emptyList()
        return runCatching { json.decodeFromString(toolCallListSerializer, raw) }.getOrDefault(emptyList())
    }

    // ---------- 上下文组装 ----------

    /**
     * 组装给模型的历史上下文：
     * - 若会话有压缩摘要，先注入摘要（覆盖 summaryUpToMessageId 之前的消息）；
     * - 只保留最近 [window] 条消息；
     * - **清洗工具调用配对**：OpenAI/Anthropic 协议都强制要求 assistant 的 tool_calls
     *   必须跟有完整的 tool 结果；任务中断（用户停止/连接断开）会留下「半截」消息，
     *   直接发送会被 API 拒绝（HTTP 400）。这里把不完整的组整组丢弃。
     */
    suspend fun toLlmMessages(
        conversationId: Long,
        /**
         * 上下文窗口（token）。> 0 时按**预算**裁剪历史。
         *
         * 这里**没有任何"多少条消息"的规则**：条数是拍脑袋的（60 条工具消息可能几千 token，
         * 也可能几十万），会让长任务在第 50 步静默丢掉"用户最初要什么"。
         * 历史多少**只由 token 预算决定**；什么时候该压缩由 AgentLoop 的 70% 那条线决定。
         */
        contextWindow: Int = 0,
        /**
         * 要不要**把最近一张截图发给模型看**。
         *
         * 由调用方按两件事决定：当前模型声明/推断支持视觉，且用户没关掉这个开关。
         * 只发**最近一张**：模型需要的是"现在屏幕什么样"，囤历史截图只会白烧 token。
         */
        visionEnabled: Boolean = false,
    ): LlmHistory {
        val conv = db.conversationDao().getById(conversationId)
        val all = db.messageDao().list(conversationId)
        val summaryId = conv?.summaryUpToMessageId ?: 0
        val afterSummary = all.filter { it.id > summaryId }
        // 唯一规则：按 token 预算从新到旧保留（预算 = 当前生效窗口的 70%，留给系统提示词/工具定义/回复、并作为压缩线）
        val windowed = HistoryWindow.pickWithinBudget(afterSummary, contextWindow)

        // 先按窗口/预算裁剪再清洗：裁剪可能切断配对，清洗负责把断口修好
        var paired = sanitizeToolPairing(windowed)
        // 裁掉开头可能残留的孤立 tool 消息
        var start = 0
        while (start < paired.size && paired[start].role == MessageRole.TOOL) start++

        // 预算兜底：pickWithinBudget 会保证"至少留最新一条"，如果它本身就超预算，
        // 这里把它裁到预算内（截断而不是整条丢掉——最新内容往往就是当前任务在说什么）
        val charBudget = HistoryWindow.budgetChars(contextWindow)
        val clipped = if (contextWindow > 0 && paired.size == 1 && paired[0].content.length > charBudget) {
            listOf(paired[0].copy(content = paired[0].content.take(charBudget) + "\n…（本条过长，已按上下文预算截断）"))
        } else {
            paired
        }

        // ---------- 送模型前瘦身（P0.2 接线，2026-11-07）----------
        // 纪律：只改"这一次发给模型的历史"，**绝不改 DB**（Room 是证据/回放源；剪枝只是上下文预算手段）。
        // 1) 工具结果剪枝：最近 HISTORY_KEEP_RECENT_MESSAGES 条消息属于当前活跃步骤，里面的工具输出
        //    必须完整；更早的超预算输出剪成"头 + 标记 + 尾"（ToolResultPruner 只返回新字符串）。
        // 2) 图片省略：历史 base64 图片按 ImageOffload 计划省略最旧的，保留最近消息的图。
        //    注意 screenshotB64（最近截图）在循环之后才单独注入，不参与这里的省略。
        val visible = clipped.drop(start)
        val protectedFrom = (visible.size - HISTORY_KEEP_RECENT_MESSAGES).coerceAtLeast(0)

        // 每条消息的图片只解析一次（循环里直接用），并按时间顺序收集"真会进上下文"的图片引用。
        // 只有 USER 消息的 base64 图会真正进上下文；工具截图是文件路径、assistant 图不参与装配——
        // 只把真会发出去的图交给计划，offloadedImages 才不会记"省略了但本来就没发"的假账。
        val imagesByMessage = HashMap<Long, List<String>>()
        val imageRefs = ArrayList<ImageOffload.MessageImageRef>()
        for (m in visible) {
            if (m.role != MessageRole.USER) continue
            val images = parseImages(m)
            if (images.isEmpty()) continue
            imagesByMessage[m.id] = images
            imageRefs += ImageOffload.MessageImageRef(messageId = m.id, imageCount = images.size)
        }
        val imagePlan = ImageOffload.plan(
            messages = imageRefs,
            maxImages = HISTORY_MAX_IMAGES,
            keepLastMessages = HISTORY_IMAGE_KEEP_LAST_MESSAGES,
        )
        val omittedImages: Map<Long, Set<Int>> =
            imagePlan.targets.associate { it.messageId to it.imageIndexes.toSet() }

        var prunedToolResults = 0
        var prunedChars = 0

        // 「让模型自己看屏幕」：把最近一张截图附在最后，它才看得见自己改的界面。
        // 注意 parseImagePaths 拿的是**文件路径**（截图存的是路径，不是 base64），
        // 这里现读现压成 JPEG —— 落盘保持无损 PNG，发给模型用压缩版。
        val screenshotB64 = if (visionEnabled) {
            runCatching {
                val last = db.messageDao().latestImageMessage(conversationId)
                val pngPath = last?.let { parseImagePaths(it).firstOrNull() }
                pngPath?.let { ScreenshotPayload.encode(java.io.File(it)) }
            }.getOrNull()
        } else {
            null
        }

        val out = ArrayList<LlmMessage>(clipped.size + 1)
        conv?.summary?.takeIf { it.isNotBlank() }?.let {
            out.add(
                LlmMessage(
                    Role.SYSTEM,
                    "## 更早对话的摘要（此前的详细对话已被压缩为以下内容）\n$it",
                ),
            )
        }
        for ((index, m) in visible.withIndex()) {
            // 工具截图由 screenshotB64 单独注入，不能再生成一条空 assistant。
            if (isLocalOnlyMessage(m)) continue
            when (m.role) {
                MessageRole.USER -> {
                    val files = parseFiles(m)
                    val images = imagesByMessage[m.id].orEmpty()
                    val omitted = omittedImages[m.id].orEmpty()
                    out.add(
                        LlmMessage(
                            role = Role.USER,
                            // 文件附件内联到正文后面（小文本带内容，二进制/超大带路径）
                            content = m.content + MessageAttachments.inlineForModel(files),
                            // 旧图按计划省略（DB 附件不变，只影响这次请求）
                            imagesBase64 = images.filterIndexed { imageIndex, _ -> imageIndex !in omitted },
                        ),
                    )
                }

                MessageRole.ASSISTANT -> out.add(
                    LlmMessage(
                        role = Role.ASSISTANT,
                        content = m.content.ifBlank { null },
                        toolCalls = parseToolCalls(m),
                        providerState = m.providerStateJson,
                    ),
                )

                MessageRole.TOOL -> {
                    // 只剪"更早"的超预算工具结果；最近几条（当前活跃步骤）原样发送。
                    val pruned = if (index < protectedFrom) {
                        ToolResultPruner.pruneText(m.content, HISTORY_TOOL_RESULT_BUDGET_CHARS)
                    } else {
                        null
                    }
                    if (pruned != null) {
                        prunedToolResults++
                        prunedChars += (
                            ToolResultPruner.measureChars(m.content) -
                                ToolResultPruner.measureChars(pruned)
                            ).coerceAtLeast(0)
                    }
                    out.add(
                        LlmMessage(
                            role = Role.TOOL,
                            content = pruned ?: m.content,
                            toolCallId = m.toolCallId,
                            toolName = m.toolName,
                        ),
                    )
                }
                // ERROR / NOTICE 不进入模型上下文
            }
        }
        // 把截图附到**最后一条用户消息**上（协议上图片属于某条消息，不能单独成一条）。
        // 如果这段历史里没有用户消息（极端情况），就补一条只带图的用户消息。
        if (screenshotB64 != null) {
            val lastUserIdx = out.indexOfLast { it.role == Role.USER }
            if (lastUserIdx >= 0) {
                out[lastUserIdx] = out[lastUserIdx].copy(
                    imagesBase64 = out[lastUserIdx].imagesBase64 + screenshotB64,
                )
            } else {
                out.add(
                    LlmMessage(
                        role = Role.USER,
                        content = "（以下是我当前屏幕的截图）",
                        imagesBase64 = listOf(screenshotB64),
                    ),
                )
            }
        }

        // 2026-11-04：窗口裁剪与摘要覆盖分开统计（见 splitHistoryCounts 注释）。
        val (dropped, summarized) = splitHistoryCounts(
            totalMessages = all.size,
            afterSummary = afterSummary.size,
            windowed = windowed.size,
            orphanStart = start,
        )
        val offloadedImages = imagePlan.skippedImages

        // 记账：签名 = 这次实际省下的量。同一会话同签名只记一次——rebuildMessages 每步都会重新
        // 装配同一段历史，不去重会把会话日志刷成噪声；签名变了（历史又变长/省得更多）才再记一条。
        if (prunedToolResults > 0 || prunedChars > 0 || offloadedImages > 0) {
            val signature = "$prunedToolResults:$prunedChars:$offloadedImages"
            if (markHistoryPruneSignature(conversationId, signature)) {
                logEvent(conversationId, SessionEventType.HISTORY_PRUNED) {
                    put("signature", signature)
                    put("prunedToolResults", prunedToolResults)
                    put("prunedChars", prunedChars)
                    put("offloadedImages", offloadedImages)
                    put("toolResultBudgetChars", HISTORY_TOOL_RESULT_BUDGET_CHARS)
                    put("keepRecentMessages", HISTORY_KEEP_RECENT_MESSAGES)
                    put("maxImages", HISTORY_MAX_IMAGES)
                    put("imageKeepLastMessages", HISTORY_IMAGE_KEEP_LAST_MESSAGES)
                }
            }
        }

        // Anthropic/Gemini 要求 messages[0] 必须是 user；裁剪/压缩后可能从 assistant/tool 开始。
        return LlmHistory(
            messages = ensureConversationStartsWithUser(out),
            droppedCount = dropped,
            summarizedCount = summarized,
            prunedToolResults = prunedToolResults,
            prunedChars = prunedChars,
            offloadedImages = offloadedImages,
        )
    }
}

/**
 * Anthropic / Gemini 都要求消息列表第一条是 user（否则 invalid_request_error）。
 * 按 token 预算裁剪、或云恢复后的历史，可能以 assistant/tool 开头——补一条最小 user 占位，
 * 比整轮 400 好得多（2026-10 协议审计 P1-2）。
 */
internal fun ensureConversationStartsWithUser(messages: List<LlmMessage>): List<LlmMessage> {
    val firstNonSystem = messages.indexOfFirst { it.role != Role.SYSTEM }
    if (firstNonSystem < 0) return messages
    if (messages[firstNonSystem].role == Role.USER) return messages
    return messages.toMutableList().apply {
        add(firstNonSystem, LlmMessage(Role.USER, "（继续之前的任务）"))
    }
}

/**
 * 历史窗口的挑选策略（纯逻辑，可单测）。
 *
 * **规则只有一条：按 token 预算装**（预算 = 当前生效窗口的 70%，2026-11-02 起）。没有"多少条消息"这一说——
 * 条数是拍脑袋的：60 条工具消息可能几千 token，也可能几十万，于是长任务会在中段
 * 静默丢掉"用户最初要什么"，模型自己也不知道为什么忘了。
 *
 * 什么时候该**压缩**由 AgentLoop 决定（用掉窗口 70% 就压）；这里只管"这次请求能带多少历史"。
 */
/**
 * 会话列表的一行预览（纯函数，可单测）：压缩空白、按角色加前缀、过长截断。
 * 工具/错误消息也给出可读前缀——列表里看到"🔧"就知道上次是工具在跑。
 */
internal fun conversationPreview(role: String, content: String, maxChars: Int = 60): String {
    // 系统提示类消息不进列表预览（"本轮执行模式：…"不是用户想看的内容）。
    // 2026-11-17 体验修复：tool/error 同样不进——工具结果是写给模型的指令体
    // （"用户拒绝执行该命令…不要重试同一命令；可以换用非破坏性的方式…"），
    // 原样亮在会话列表既吓人又泄内部话术。列表取"最后一条用户/助手消息"（SQL 已过滤），
    // 这里返回空做第二道防御（万一别的调用点传进来）。
    if (role == MessageRole.NOTICE || role == MessageRole.TOOL || role == MessageRole.ERROR) return ""
    val text = content.replace(Regex("\\s+"), " ").trim()
    if (text.isBlank()) return ""
    return if (text.length > maxChars) text.take(maxChars).trimEnd() + "…" else text
}

object HistoryWindow {

    /**
     * 预算占窗口的比例：剩下的留给系统提示词 + 工具定义 + 回复。
     *
     * 2026-11-02 用户拍板：**按“当前实际生效窗口”的 70% 使用/压缩**（1M 窗口≈70 万、
     * 中转站 27 万≈18.9 万、用户手动设置的窗口同理），不再使用 80k/92k 绝对硬顶。
     * 代价：大窗口模型的长任务每步可能发送数十万 token（成本上升，产品接受）。
     */
    const val BUDGET_RATIO = 0.70

    /**
     * 预算的**安全上限**（不是产品规则，只防 int 溢出/窗口字段被填成天文数字）。
     * 设置页允许手动填到 2,000,000，70% = 1,400,000，所以上限取 1.4M。
     *
     * 历史说明：2026-10-27 曾把这里收到 80k（当时为控成本）；2026-11-02 用户要求
     * 按实际窗口 70% 压缩，已取消 80k 硬顶。
     */
    const val MAX_BUDGET_TOKENS = 1_400_000

    /** 预算下限：窗口取得很小时也不能把历史饿死。 */
    const val MIN_BUDGET_TOKENS = 4_000

    /** 给单条消息的固定开销（role/分隔符），与 TokenEstimator.estimateMessages 保持一致。 */
    private const val PER_MESSAGE_OVERHEAD = 8

    /** 历史预算（token）。contextWindow <= 0 表示不限制窗口，按安全上限处理。 */
    fun budgetTokens(contextWindow: Int): Int {
        if (contextWindow <= 0) return MAX_BUDGET_TOKENS
        return (contextWindow * BUDGET_RATIO).toInt()
            .coerceAtMost(MAX_BUDGET_TOKENS)
            .coerceAtLeast(MIN_BUDGET_TOKENS)
    }

    /**
     * 历史内容的字符预算：CJK 大约 1 字 = 1 token，所以按 1:1 折算，
     * 并留出固定开销的空间。用于"最新那条本身太长"时的兜底裁剪。
     */
    fun budgetChars(contextWindow: Int): Int =
        budgetTokens(contextWindow).coerceAtMost(Int.MAX_VALUE / 2) - 200

    /**
     * 从 [candidates]（按时间正序）里挑出**能放进预算的最近一段**。
     *
     * 关键行为：**永远至少保留最新的一条**。以前极端情况下会返回空列表——
     * 那等于模型彻底看不到上下文，比"超一点预算"糟得多。
     *
     * @param contextWindow <= 0 表示"不限制"，原样返回。
     */
    fun pickWithinBudget(
        candidates: List<MessageEntity>,
        contextWindow: Int,
    ): List<MessageEntity> {
        if (contextWindow <= 0 || candidates.isEmpty()) return candidates
        val budget = budgetTokens(contextWindow)
        var used = 0
        var start = candidates.size
        while (start > 0) {
            val entity = candidates[start - 1]
            // 口径与实发请求对齐：正文 + 工具调用参数 + 图片（图片按 ~1500 token/张估）
            val cost = TokenEstimator.estimate(entity.content) +
                TokenEstimator.estimate(entity.toolCallsJson.orEmpty()) +
                MessageAttachments.parseImages(entity.attachmentsJson).size * 1_500 +
                PER_MESSAGE_OVERHEAD
            if (used + cost > budget) break
            used += cost
            start--
        }
        // 一条都没放下：至少留最新那条（内容过长的裁剪交给 toLlmMessages 处理）
        if (start == candidates.size) return listOf(candidates.last())
        return candidates.drop(start)
    }
}

/**
 * 删除消息是否让压缩摘要失效（纯函数，可单测）。
 *
 * 摘要覆盖范围是 `id <= summaryUpToMessageId`；只要删除范围里最小的 id 落进这个区间，
 * 摘要就包含了用户已删除的内容 → 必须清掉，否则它仍会作为 SYSTEM 提示注入模型上下文。
 */
internal object SummaryInvalidation {
    fun shouldClear(summaryUpToMessageId: Long, firstDeletedMessageId: Long): Boolean =
        summaryUpToMessageId > 0L && firstDeletedMessageId > 0L &&
            firstDeletedMessageId <= summaryUpToMessageId
}

/**
 * 「上次请求实际用量」是否已被压缩作废（纯函数，可单测）。
 *
 * 压缩会写一条持久提示（[com.mobileagent.agent.CompactionNotice]）。只要这条提示比
 * 记录 promptTokens 的那条消息**更新**，就说明中间发生过压缩：历史已换成摘要 + 尾窗，
 * 压缩前那个体积不再代表当前上下文。两个 bug 的共同根因都在这里——
 * 过时的实际用量不能继续参与界面显示与压缩判断。
 *
 * @param lastUsageMessageId 最近一条带 promptTokens 的消息 id（0/负 = 没有）
 * @param lastCompactionMessageId 最近一条压缩提示消息 id（0 = 从未压缩）
 */
internal object ContextUsageFreshness {
    fun isStale(lastUsageMessageId: Long, lastCompactionMessageId: Long): Boolean =
        lastUsageMessageId > 0L && lastCompactionMessageId > lastUsageMessageId
}

