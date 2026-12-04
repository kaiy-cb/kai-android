package com.mobileagent.data.repo

/**
 * 新话题的默认模型（`providerId::modelId`）。
 *
 * 为什么要有这一层：话题级模型（0.1.26 起）要求**每个话题在创建那一刻**记下自己用的模型。
 * 创建入口不止一个（聊天页、会话列表、删除后自动新建、云端恢复、App 启动兜底），
 * 每个入口各写一遍迟早会漏——真机已经漏了「会话列表新建」这一个。
 *
 * 做成可注入的小接口后，由 [ConversationRepository.createConversation] 统一写入，
 * 所有入口自然一致；单测里也能直接给一个假实现，不用构造真实的 DataStore。
 */
fun interface DefaultModelKeyProvider {
    suspend fun current(): String?
}
