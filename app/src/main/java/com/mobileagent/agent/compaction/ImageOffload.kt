package com.mobileagent.agent.compaction

/**
 * 图片省略（移植自 DeepSeek Harness `compaction/compaction-image-offload` 的设计，MIT；
 * 见 `THIRD_PARTY_NOTICES.md` 与 `docs/DESIGN-COMPACTION-ENHANCEMENTS.md`）。
 *
 * 背景：长会话里历史截图会持续吃 token（每张图约 1000+ token）。DSH 的做法是：
 * 只保留最近若干张图，**更早的按"精确消息 + 图片下标"省略**，并在日志里记账（可回放）。
 *
 * KAI 的 v1 版本是**纯规划器**：输入"按时间从旧到新排列的消息 + 每条消息的图片数"，
 * 输出"哪些消息的哪些图片下标应被省略"。实际省略动作由上下文装配层执行（v1 不改落库内容）。
 *
 * 规则：
 * 1. 最近 [keepLastMessages] 条消息里的图片**永不省略**（用户刚发的图必须能看见）；
 * 2. 更早的消息里，从**最旧的图片**开始省略，直到保留下来的图片数 ≤ [maxImages]；
 * 3. 返回按消息分组、下标升序的结果；没有需要省略的返回空计划。
 */
object ImageOffload {

    /** 一条消息的图片数量引用（不携带 base64，规划器不需要内容）。 */
    data class MessageImageRef(
        val messageId: Long,
        val imageCount: Int,
    )

    /** 一条消息上被省略的图片下标（0-based，按该消息内图片顺序）。 */
    data class ImageOffloadTarget(
        val messageId: Long,
        val imageIndexes: List<Int>,
    )

    data class ImageOffloadPlan(
        /** 需要省略的目标（按消息出现顺序）。 */
        val targets: List<ImageOffloadTarget>,
        /** 被省略的图片总数。 */
        val skippedImages: Int,
        /** 计划保留的图片总数（含受保护的最新消息）。 */
        val keptImages: Int,
    ) {
        val isEmpty: Boolean get() = skippedImages == 0
    }

    /**
     * 计算省略计划。
     * @param messages 从旧到新排列的消息图片引用；
     * @param maxImages 上下文里最多保留的图片数（0 = 只保留受保护的最新消息图片）；
     * @param keepLastMessages 最近多少条消息受保护（<0 视为 0）。
     */
    fun plan(
        messages: List<MessageImageRef>,
        maxImages: Int,
        keepLastMessages: Int = 3,
    ): ImageOffloadPlan {
        if (messages.isEmpty()) return ImageOffloadPlan(emptyList(), 0, 0)
        val max = maxImages.coerceAtLeast(0)
        val protectedFrom = (messages.size - keepLastMessages.coerceAtLeast(0)).coerceAtLeast(0)

        // 按出现顺序展开所有图片（旧 → 新）：(消息下标, 消息内图片下标, 是否受保护)
        data class Occurrence(val messageIndex: Int, val imageIndex: Int, val protected: Boolean)

        val occurrences = ArrayList<Occurrence>()
        messages.forEachIndexed { index, ref ->
            val count = ref.imageCount.coerceAtLeast(0)
            for (imageIndex in 0 until count) {
                occurrences += Occurrence(index, imageIndex, index >= protectedFrom)
            }
        }
        val total = occurrences.size
        if (total <= max) {
            return ImageOffloadPlan(emptyList(), skippedImages = 0, keptImages = total)
        }

        val protectedCount = occurrences.count { it.protected }
        // 非受保护图片里能保留多少（从新往旧保留，等价于从旧往新省略）
        val keepFromOlder = (max - protectedCount).coerceAtLeast(0)
        val older = occurrences.filterNot { it.protected }
        val toSkip = older.take((older.size - keepFromOlder).coerceAtLeast(0))

        if (toSkip.isEmpty()) {
            return ImageOffloadPlan(emptyList(), skippedImages = 0, keptImages = total)
        }
        val skippedByMessage = LinkedHashMap<Long, MutableList<Int>>()
        for (occurrence in toSkip) {
            val ref = messages[occurrence.messageIndex]
            skippedByMessage.getOrPut(ref.messageId) { ArrayList() }.add(occurrence.imageIndex)
        }
        val targets = skippedByMessage.map { (messageId, indexes) ->
            ImageOffloadTarget(messageId, indexes.sorted())
        }
        return ImageOffloadPlan(
            targets = targets,
            skippedImages = toSkip.size,
            keptImages = total - toSkip.size,
        )
    }
}
