package com.mobileagent.llm

/**
 * 图片请求的渠道过滤（第三步，只修"有图别切到盲模型"）。
 *
 * 背景：任务开始时按当前渠道模型判断能力；运行中切到备用渠道后，系统提示词/能力
 * 判断不会重建。折中方案：**只要这一轮消息里带图片，就只允许切换到支持视觉的路线**；
 * 没有支持视觉的备用渠道时保持当前渠道、不切换（换了也会 400，属于"换了也没用"）。
 * 无图请求不受影响，行为与第二步完全一致。
 */
object VisionRoutePolicy {

    /**
     * @return null = 不限制（无图请求）；
     *         emptySet = 有图但没有任何支持视觉的路线（禁止切换）；
     *         其它 = 只允许切到这些路线下标。
     */
    fun allowedSwitchIndices(routes: List<ChannelRoute>, requireVision: Boolean): Set<Int>? {
        if (!requireVision) return null
        return routes.indices.filter { routes[it].supportsVision }.toSet()
    }

    /** 这一轮的消息里是否带图片（用户附图 / 工具截图）。 */
    fun hasImages(messages: List<LlmMessage>): Boolean =
        messages.any { it.imagesBase64.isNotEmpty() }
}
