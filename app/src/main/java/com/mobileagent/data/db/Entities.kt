package com.mobileagent.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "conversations")
data class ConversationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val createdAt: Long,
    @ColumnInfo(defaultValue = "0") val updatedAt: Long = 0,
    /** 上下文压缩产生的历史摘要；非空时注入模型上下文 */
    val summary: String? = null,
    /** 摘要覆盖到的消息 id（此 id 及之前的消息已被压缩） */
    @ColumnInfo(defaultValue = "0") val summaryUpToMessageId: Long = 0,
    /** 工作区目录（手机上的文件夹路径）；文件与命令操作默认在此目录进行 */
    val workspacePath: String? = null,
    /** 会话工作模式：default / plan / goal */
    @ColumnInfo(defaultValue = "default") val mode: String = "default",
    /**
     * 话题级模型选择：`providerId::modelId`。
     *
     * 0.1.26 起「每个话题记住自己用的模型」就存这一列（曾用于已删除的会话级覆盖，
     * 列保留是为 Room schema 稳定）。null = 跟随全局默认（老库/读取设置失败兜底）；
     * 新话题在 ConversationRepository.createConversation 时统一写入创建时的全局默认。
     */
    val modelOverride: String? = null,
    /**
     * 话题级执行深度（AgentLevel.id：fast/standard/expert/auto）。
     *
     * 用户要求：**每个话题各自记住自己的执行深度**，互不影响；新话题创建时继承当时的全局默认。
     * null = 老版本升级上来的话题，打开时用全局默认补齐（见 ConversationRepository）。
     */
    val agentLevel: String? = null,
)

object MessageRole {
    const val USER = "user"
    const val ASSISTANT = "assistant"
    const val TOOL = "tool"

    /** 本地错误提示，展示给用户但不进入模型上下文 */
    const val ERROR = "error"

    /** 本地提示（如「上下文已压缩」分割线），展示给用户但不进入模型上下文 */
    const val NOTICE = "notice"
}

@Entity(
    tableName = "messages",
    // conversationId：按会话读消息；createdAt：用量统计/近 N 天聚合（审计 P2：之前全表扫）
    indices = [Index("conversationId"), Index("createdAt")],
)
data class MessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val conversationId: Long,
    val role: String,
    val content: String,
    /** assistant 消息携带的工具调用（JSON 序列化的 List<LlmToolCall>） */
    val toolCallsJson: String? = null,
    /** tool 消息对应的调用 id */
    val toolCallId: String? = null,
    val toolName: String? = null,
    val toolOk: Boolean? = null,
    val elapsedMs: Long? = null,
    /** 本次请求的上下文 token 数（由服务端返回的 usage 记录） */
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    /** 命中缓存的输入 token（各协议口径下的 cached tokens）；供成本统计 */
    val cachedTokens: Int? = null,
    /** 计费用：这次请求实际用的模型 id（快照，防后面切换模型算错价） */
    val modelId: String? = null,
    /** 模型的思考链（reasoning）；仅本地展示，不回传模型上下文 */
    val thinking: String? = null,
    /** 用户附加的图片（JSON 数组，元素为 base64 JPEG） */
    val attachmentsJson: String? = null,
    /**
     * 协议私有状态（原样存、原样回放）。目前用于 Anthropic 的 thinking 块（含 signature）：
     * 开扩展思考 + 工具调用时，下一轮必须原样回传，否则官方会 400。
     */
    val providerStateJson: String? = null,
    val createdAt: Long,
)

/**
 * 排队消息（P1-9）：运行中的会话里用户继续发的消息，落库一份**防进程死亡丢失**。
 *
 * 内存里的队列（RunCoordinator）是工作副本，每次增删都整体重写这张表；
 * App 重启时按会话恢复回内存队列——消息还在，由用户决定"立即发送"还是撤回。
 */
@Entity(
    tableName = "queued_messages",
    indices = [Index("conversationId")],
)
data class QueuedMessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val conversationId: Long,
    val text: String,
    /** 图片 base64 与文件附件（与消息表同一套编码，见 MessageAttachments.encode） */
    val attachmentsJson: String? = null,
    val createdAt: Long,
)

/** 技能：一段可复用的领域指令，启用后注入系统提示词，或用 /名称 在对话中调用。 */
@Entity(tableName = "skills")
data class SkillEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val description: String,
    val content: String,
    val enabled: Boolean = true,
    val builtin: Boolean = false,
    val createdAt: Long,
)

/** MCP 插件服务器配置与工具缓存。 */
@Entity(tableName = "mcp_servers")
data class McpServerEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val url: String,
    /** 附加请求头（JSON 对象字符串，如 {"Authorization":"Bearer x"}） */
    val headersJson: String? = null,
    val enabled: Boolean = true,
    /** 用户显式勾选后允许连接局域网/本机地址（默认拒绝，见 UrlGuard） */
    @ColumnInfo(defaultValue = "0") val allowPrivate: Boolean = false,
    val statusText: String? = null,
    /** tools/list 结果缓存（JSON 序列化的 List<McpToolDef>） */
    val toolsJson: String? = null,
    @ColumnInfo(defaultValue = "0") val toolCount: Int = 0,
    @ColumnInfo(defaultValue = "0") val lastSyncAt: Long = 0,
    val createdAt: Long,
)
