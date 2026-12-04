package com.mobileagent.data.db

/**
 * 消息列表的轻量投影（P0-8）：聊天页只需要这些列。
 *
 * 刻意**不查** `thinking`（思考链，几 KB~几十 KB）与 `providerStateJson`（协议私有状态）：
 * - 思考链只带长度 [thinkingLength] 用于"已深度思考（N 字）"摘要，用户点开时才按 id 懒加载全文
 *   （见 ConversationRepository.thinkingOf）；
 * - `attachmentsJson` 必须保留：用户气泡里的图片/文件附件靠它解析。
 *
 * 保留现有 `MessageDao.observe()/list()` 不动：上下文构建（toLlmMessages）仍要整行实体。
 */
data class MessageRow(
    val id: Long,
    val conversationId: Long,
    val role: String,
    val content: String,
    val toolCallsJson: String? = null,
    val toolCallId: String? = null,
    val toolName: String? = null,
    val toolOk: Boolean? = null,
    val elapsedMs: Long? = null,
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    val cachedTokens: Int? = null,
    val modelId: String? = null,
    val attachmentsJson: String? = null,
    val createdAt: Long,
    /** 思考链字符数（`COALESCE(length(thinking), 0)`；正文按需懒加载）。 */
    val thinkingLength: Int = 0,
)
