package com.mobileagent.data.repo

/**
 * 新话题的默认执行深度（`AgentLevel.id`）。
 *
 * 用户要求：每个话题记住自己的执行深度、互不影响；**新话题在创建那一刻**继承当前的全局默认。
 * 这一层和 [DefaultModelKeyProvider] 同思路：所有创建入口统一走
 * [ConversationRepository.createConversation]，避免某个入口漏写。
 */
fun interface DefaultAgentLevelProvider {
    suspend fun current(): String?
}
