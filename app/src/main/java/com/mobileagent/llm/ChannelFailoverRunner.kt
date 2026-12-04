package com.mobileagent.llm

import kotlinx.coroutines.CancellationException

/**
 * 非流式辅助请求（上下文压缩 / 子代理 / 标题生成）的渠道切换。
 *
 * 与主循环同一套错误分类与 429 冷却：失败按渠道顺序换下一条路线，
 * 全部失败或遇到"换了也没用"的错误就抛最后一个错误。不落盘、不含 Key。
 */
object ChannelFailoverRunner {

    /** 过滤掉仍在 429 冷却的路线；全都在冷却时退回原列表（宁可试一次也别直接失败）。 */
    fun availableRoutes(routes: List<ChannelRoute>): List<ChannelRoute> {
        val now = System.currentTimeMillis()
        val fresh = routes.filter { KeyCooldownStore.remainingMs(it.slotId, now) <= 0L }
        return fresh.ifEmpty { routes }
    }

    suspend fun <T> run(
        routes: List<ChannelRoute>,
        attempt: suspend (route: ChannelRoute) -> T,
    ): T {
        require(routes.isNotEmpty()) { "没有可用的模型渠道" }
        var last: Throwable? = null
        for (route in availableRoutes(routes)) {
            try {
                return attempt(route)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                last = t
                if (!KeyFailoverPolicy.shouldSwitch(t)) throw t
                if (KeyFailoverPolicy.isRateLimited(t)) {
                    KeyCooldownStore.mark(route.slotId)
                }
            }
        }
        throw last ?: IllegalStateException("所有渠道都不可用")
    }
}
