package com.mobileagent.llm

/**
 * 渠道（供应商）自动切换顺序的纯逻辑（多 Key 第二步）。
 *
 * 用户可以在「模型服务商」页调整渠道顺序：当前渠道失败时，按顺序试下一个渠道。
 * 这里只算"该按什么顺序试"，不读存储、不碰 Key，便于单测。
 */
object ChannelOrder {

    /**
     * @param activeProviderId 当前正在用的渠道
     * @param configuredProviderIds 已配置（有档案）的渠道，按添加/档案顺序
     * @param storedOrder 用户保存的渠道顺序（可能包含已删除/已停用的 id）
     * @param disabled 用户手动停用、不参与自动切换的渠道
     * @param autoFailover 总开关（关掉时只用当前渠道，行为与旧版一致）
     */
    fun resolve(
        activeProviderId: String,
        configuredProviderIds: List<String>,
        storedOrder: List<String>,
        disabled: Set<String>,
        autoFailover: Boolean,
    ): List<String> {
        if (!autoFailover) return listOf(activeProviderId)
        val configured = configuredProviderIds.toSet()
        val resolved = LinkedHashSet<String>()
        // 1) 用户显式顺序里、仍存在且启用的渠道
        storedOrder.forEach { id ->
            if (id in configured && id !in disabled) resolved += id
        }
        // 2) 当前渠道默认排最前（用户没有显式排序时就是它打头）
        if (activeProviderId !in disabled) {
            val ordered = linkedSetOf(activeProviderId)
            ordered += resolved
            resolved.clear()
            resolved += ordered
        }
        // 3) 没出现在顺序里的已配置渠道，按原顺序追加（新加的渠道自动成为候选，随后可拖动）
        configuredProviderIds.forEach { id ->
            if (id !in resolved && id !in disabled) resolved += id
        }
        return resolved.toList()
    }
}

/**
 * 一条可切换的调用路线：某渠道的某把 Key + 完整模型配置。
 * AgentLoop 按顺序尝试；同一渠道的多把 Key 会展开成多条（第 1 把是主 Key）。
 */
data class ChannelRoute(
    val providerId: String,
    val label: String,
    val model: String,
    val keyIndex: Int,
    val keyCount: Int,
    val config: LlmConfig,
    /** 该路线模型是否支持看图（第三步：有图请求不切到盲模型）。默认 true 便于老测试兼容。 */
    val supportsVision: Boolean = true,
) {
    /** 稳定标识：429 冷却按"渠道 + 第几把 Key"跨任务记忆。 */
    val slotId: String get() = providerId + "#" + keyIndex
}

/** 设置页「渠道顺序」用的展示信息。 */
data class ChannelInfo(
    val providerId: String,
    val label: String,
    val model: String,
    val enabled: Boolean,
    val hasKey: Boolean,
    val keyCount: Int,
)
