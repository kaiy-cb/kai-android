package com.mobileagent.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface ConversationDao {

    @Query("SELECT * FROM conversations ORDER BY updatedAt DESC, id DESC")
    fun observeAll(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations ORDER BY updatedAt DESC, id DESC")
    suspend fun listAll(): List<ConversationEntity>

    @Query("SELECT * FROM conversations WHERE id = :id")
    suspend fun getById(id: Long): ConversationEntity?

    @Query("SELECT * FROM conversations ORDER BY updatedAt DESC, id DESC LIMIT 1")
    suspend fun latest(): ConversationEntity?

    /** 最近一个"有消息内容"的会话（用于自动化/异常路径兜底，避免落到空会话）。 */
    @Query(
        "SELECT * FROM conversations WHERE " +
            "(SELECT COUNT(*) FROM messages WHERE messages.conversationId = conversations.id) > 0 " +
            "ORDER BY updatedAt DESC, id DESC LIMIT 1",
    )
    suspend fun latestNonEmpty(): ConversationEntity?

    @Insert
    suspend fun insert(entity: ConversationEntity): Long

    @Update
    suspend fun update(entity: ConversationEntity)

    @Query("UPDATE conversations SET title = :title WHERE id = :id")
    suspend fun updateTitle(id: Long, title: String)

    @Query("UPDATE conversations SET updatedAt = :time WHERE id = :id")
    suspend fun touch(id: Long, time: Long)

    @Query("UPDATE conversations SET summary = :summary, summaryUpToMessageId = :upToId WHERE id = :id")
    suspend fun updateSummary(id: Long, summary: String, upToId: Long)

    @Query("UPDATE conversations SET workspacePath = :path WHERE id = :id")
    suspend fun updateWorkspace(id: Long, path: String?)

    @Query("UPDATE conversations SET mode = :mode WHERE id = :id")
    suspend fun updateMode(id: Long, mode: String)

    /** 每个话题自己的模型选择（providerId::modelId）；null = 跟随全局默认。 */
    @Query("UPDATE conversations SET modelOverride = :value WHERE id = :id")
    suspend fun updateModelOverride(id: Long, value: String?)

    /** 每个话题自己的执行深度（fast/standard/expert/auto）。 */
    @Query("UPDATE conversations SET agentLevel = :value WHERE id = :id")
    suspend fun updateAgentLevel(id: Long, value: String?)

    /** 老版本升级上来的话题没有自己的档位记录：用升级时的全局默认补齐。 */
    @Query("UPDATE conversations SET agentLevel = :value WHERE agentLevel IS NULL OR agentLevel = ''")
    suspend fun backfillAgentLevel(value: String)

    /** 老版本升级上来的话题没有自己的模型记录：用升级时的全局默认补齐，避免之后切换话题被带跑。 */
    @Query("UPDATE conversations SET modelOverride = :value WHERE modelOverride IS NULL OR modelOverride = ''")
    suspend fun backfillModelOverride(value: String)

    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun delete(id: Long)

    /** 一键清空全部历史（功能 6）。 */
    @Query("DELETE FROM conversations")
    suspend fun deleteAll()
}

@Dao
interface MessageDao {

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY id ASC")
    fun observe(conversationId: Long): Flow<List<MessageEntity>>

    /**
     * 聊天页专用的轻量投影（P0-8）：**不查 thinking 正文**，只带它的字符数。
     * 长会话里 thinking 每行几 KB~几十 KB，整行 SELECT→每次 emit 都重新分配几十 MB；
     * 投影后每帧只搬运正文/工具/附件等展示必需字段。
     */
    @Query(
        "SELECT id, conversationId, role, content, toolCallsJson, toolCallId, toolName, toolOk, " +
            "elapsedMs, promptTokens, completionTokens, cachedTokens, modelId, attachmentsJson, createdAt, " +
            "COALESCE(length(thinking), 0) AS thinkingLength " +
            "FROM messages WHERE conversationId = :conversationId ORDER BY id ASC",
    )
    fun observeRows(conversationId: Long): Flow<List<MessageRow>>

    /** 历史消息展开思考卡时按 id 懒加载思考链正文（只读这一个列）。 */
    @Query("SELECT thinking FROM messages WHERE id = :id")
    suspend fun thinkingOf(id: Long): String?

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY id ASC")
    suspend fun list(conversationId: Long): List<MessageEntity>

    /**
     * 最近一条**带图片附件**的消息（工具截图）。
     *
     * 为什么单独查：截图要"能发给模型看"，但**只发最近一张**——把历史截图都塞进上下文
     * 会白烧大量 token（一张图按千级 token 计），模型也只需要知道"现在屏幕什么样"。
     */
    @Query(
        "SELECT * FROM messages WHERE conversationId = :conversationId " +
            "AND attachmentsJson LIKE '%/%' ORDER BY id DESC LIMIT 1",
    )
    suspend fun latestImageMessage(conversationId: Long): MessageEntity?

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId AND id <= :upToId ORDER BY id ASC")
    suspend fun listUpTo(conversationId: Long, upToId: Long): List<MessageEntity>

    @Query("SELECT COUNT(*) FROM messages WHERE conversationId = :conversationId")
    suspend fun count(conversationId: Long): Int

    /** 全库消息内容搜索（会话列表搜索用；只取必要列，避免把大工具输出整行读进内存）。 */
    @Query(
        "SELECT conversationId AS conversationId, content AS content FROM messages " +
            "WHERE content LIKE '%' || :query || '%' ORDER BY id DESC LIMIT 300",
    )
    suspend fun searchMessages(query: String): List<MessageSearchRow>

    @Query("SELECT COALESCE(MAX(id), 0) FROM messages WHERE conversationId = :conversationId")
    suspend fun lastMessageId(conversationId: Long): Long

    /**
     * 每个会话的最后一条消息（会话列表预览用）。
     * 一条 SQL 取全部，避免"每个会话查一次"的 N+1；Room 会在 messages 变化时自动重新发射。
     */
    @Query(
        "SELECT conversationId, content, role FROM messages " +
            // 2026-11-08 发布前验收修复：列表预览不能是系统 notice（如"本轮执行模式：…"），
            // 2026-11-17 体验修复：tool/error 也不能当预览——工具结果是写给模型的指令体
            // （"用户拒绝执行该命令…不要重试同一命令"），原样亮在会话列表既吓人又泄内部话术；
            // 取"最后一条用户/助手消息"。
            "WHERE role NOT IN ('notice', 'tool', 'error') AND id IN (" +
            "SELECT MAX(id) FROM messages WHERE role NOT IN ('notice', 'tool', 'error') " +
            "GROUP BY conversationId)",
    )
    fun observeLastMessages(): Flow<List<LastMessageRow>>

    /**
     * "消息表变了"的轻量信号（云同步的自动触发用）。
     *
     * 只取两个标量：总条数 + 最大 id——**不 SELECT 任何内容大字段**（messages 是最大最热的表，
     * 监听它不能每次都把整行读进内存）。Room 会在 messages 表任何写入（INSERT/UPDATE/DELETE）
     * 后重新执行本查询并发射；值本身不参与业务判断，调用方只把它当"有变化"的闹钟用。
     */
    @Query("SELECT COUNT(*) AS total, COALESCE(MAX(id), 0) AS lastId FROM messages")
    fun observeChangeTicks(): Flow<MessageChangeTick>

    @Query(
        "SELECT promptTokens FROM messages WHERE conversationId = :conversationId " +
            "AND promptTokens IS NOT NULL ORDER BY id DESC LIMIT 1",
    )
    suspend fun lastPromptTokens(conversationId: Long): Int?

    /** 最近一条带真实用量（promptTokens）的消息 id：判断这条用量是否已被压缩作废时用。 */
    @Query(
        "SELECT COALESCE(MAX(id), 0) FROM messages WHERE conversationId = :conversationId " +
            "AND promptTokens IS NOT NULL",
    )
    suspend fun lastPromptTokensMessageId(conversationId: Long): Long

    /**
     * 最近一条以 [prefix] 开头的本地提示消息 id。
     * 目前用于识别「上下文已压缩」这条持久标记（见 `CompactionNotice`）。
     */
    @Query(
        "SELECT COALESCE(MAX(id), 0) FROM messages WHERE conversationId = :conversationId " +
            "AND role = 'notice' AND content LIKE :prefix || '%'",
    )
    suspend fun lastNoticeIdWithPrefix(conversationId: Long, prefix: String): Long

    @Insert
    suspend fun insert(entity: MessageEntity): Long

    @Query("DELETE FROM messages WHERE conversationId = :conversationId")
    suspend fun deleteAll(conversationId: Long)

    @Query("DELETE FROM messages")
    suspend fun deleteAllMessages()

    /** 删除某条消息及其之后的所有消息（用于「编辑重发」回退）。 */
    @Query("DELETE FROM messages WHERE conversationId = :conversationId AND id >= :messageId")
    suspend fun deleteFrom(conversationId: Long, messageId: Long)

    /** 多选删除指定消息（只允许当前会话内的 id）。 */
    @Query("DELETE FROM messages WHERE conversationId = :conversationId AND id IN (:ids)")
    suspend fun deleteByIds(conversationId: Long, ids: List<Long>)

    // ---------------- 成本聚合（P0-5）----------------

    /** 全库 token 总账（按会话或全局）。注意 promptTokens 是"每步快照"不是增量，计费口径见 CostStats。 */
    @Query(
        "SELECT conversationId, modelId, COUNT(*) as requestCount, SUM(promptTokens) as promptTokens, " +
            "SUM(completionTokens) as completionTokens, SUM(cachedTokens) as cachedTokens " +
            "FROM messages WHERE promptTokens IS NOT NULL " +
            "AND (:conversationId IS NULL OR conversationId = :conversationId) " +
            "GROUP BY conversationId, modelId",
    )
    suspend fun usageByModel(conversationId: Long?): List<UsageRow>

    /** 一行聚合：请求次数与三路 token 合计（全局）。 */
    @Query(
        "SELECT COUNT(*) FROM messages WHERE promptTokens IS NOT NULL",
    )
    suspend fun requestCount(): Int

    /**
     * 用量页（「我的 → 用量统计」）：近 N 天按模型聚合。
     *
     * 为什么用 promptTokens IS NOT NULL 过滤：只有真正发起过模型请求的 assistant 消息才有 usage；
     * 用户消息/tool 消息没有，不过滤会把请求次数算多。
     */
    @Query(
        "SELECT 0 AS conversationId, modelId, COUNT(*) AS requestCount, " +
            "SUM(promptTokens) AS promptTokens, SUM(completionTokens) AS completionTokens, " +
            "SUM(cachedTokens) AS cachedTokens " +
            "FROM messages WHERE promptTokens IS NOT NULL AND createdAt >= :since AND role = 'assistant' " +
            "GROUP BY modelId ORDER BY SUM(promptTokens) DESC",
    )
    suspend fun usageByModelSince(since: Long): List<UsageRow>
}

/** 会话列表预览的一行：某会话的最后一条消息。 */
data class LastMessageRow(
    val conversationId: Long,
    val content: String,
    val role: String,
)

/**
 * 消息表的变化信号：总条数 + 最后一条消息 id。
 *
 * 两个字段都只是标量（没有消息正文），供云同步的自动触发当"表变了"的闹钟；
 * 见 [MessageDao.observeChangeTicks]。
 */
data class MessageChangeTick(
    val total: Int,
    val lastId: Long,
)

/** 成本聚合的一行：某会话 + 某模型的用量合计。 */
data class UsageRow(
    val conversationId: Long,
    val modelId: String?,
    val requestCount: Int,
    val promptTokens: Long?,
    val completionTokens: Long?,
    val cachedTokens: Long?,
)

@Dao
interface QueuedMessageDao {

    @Query("SELECT * FROM queued_messages WHERE conversationId = :conversationId ORDER BY id ASC")
    suspend fun list(conversationId: Long): List<QueuedMessageEntity>

    @Query("SELECT * FROM queued_messages ORDER BY conversationId ASC, id ASC")
    suspend fun listAll(): List<QueuedMessageEntity>

    @Insert
    suspend fun insert(entity: QueuedMessageEntity): Long

    @Query("DELETE FROM queued_messages WHERE conversationId = :conversationId")
    suspend fun deleteAll(conversationId: Long)

    @Query("DELETE FROM queued_messages")
    suspend fun deleteAllQueued()

    @Query("SELECT COUNT(*) FROM queued_messages WHERE conversationId = :conversationId")
    suspend fun count(conversationId: Long): Int
}

@Dao
interface SkillDao {

    @Query("SELECT * FROM skills ORDER BY builtin DESC, id ASC")
    fun observeAll(): Flow<List<SkillEntity>>

    @Query("SELECT * FROM skills WHERE enabled = 1 ORDER BY builtin DESC, id ASC")
    suspend fun listEnabled(): List<SkillEntity>

    @Query("SELECT * FROM skills ORDER BY builtin DESC, id ASC")
    suspend fun listAll(): List<SkillEntity>

    @Query("SELECT * FROM skills WHERE name = :name COLLATE NOCASE LIMIT 1")
    suspend fun findByName(name: String): SkillEntity?

    @Query("SELECT COUNT(*) FROM skills")
    suspend fun count(): Int

    @Insert
    suspend fun insert(entity: SkillEntity): Long

    @Update
    suspend fun update(entity: SkillEntity)

    @Query("UPDATE skills SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean)

    @Query("DELETE FROM skills WHERE id = :id")
    suspend fun delete(id: Long)
}

@Dao
interface McpServerDao {

    @Query("SELECT * FROM mcp_servers ORDER BY id ASC")
    fun observeAll(): Flow<List<McpServerEntity>>

    @Query("SELECT * FROM mcp_servers WHERE enabled = 1 ORDER BY id ASC")
    suspend fun listEnabled(): List<McpServerEntity>

    @Query("SELECT * FROM mcp_servers ORDER BY id ASC")
    suspend fun listAll(): List<McpServerEntity>

    @Query("SELECT * FROM mcp_servers WHERE id = :id")
    suspend fun getById(id: Long): McpServerEntity?

    @Insert
    suspend fun insert(entity: McpServerEntity): Long

    @Update
    suspend fun update(entity: McpServerEntity)

    @Query("UPDATE mcp_servers SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean)

    @Query("DELETE FROM mcp_servers WHERE id = :id")
    suspend fun delete(id: Long)
}

/** 消息全文搜索命中（只用于会话列表的匹配片段展示）。 */
data class MessageSearchRow(
    val conversationId: Long,
    val content: String,
)
