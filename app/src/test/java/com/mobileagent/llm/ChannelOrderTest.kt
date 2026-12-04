package com.mobileagent.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 渠道自动切换顺序的纯逻辑测试（多 Key 第二步）。
 *
 * 用户要的效果：可以配置多个渠道，并自己调整"这个挂了用下一个、再用下一个"的顺序。
 */
class ChannelOrderTest {

    private fun resolve(
        active: String = "deepseek",
        configured: List<String> = listOf("deepseek", "openai", "zhipu"),
        order: List<String> = emptyList(),
        disabled: Set<String> = emptySet(),
        auto: Boolean = true,
    ) = ChannelOrder.resolve(active, configured, order, disabled, auto)

    @Test
    fun autoFailoverOff_onlyUsesActiveChannel() {
        assertEquals(listOf("deepseek"), resolve(auto = false))
    }

    @Test
    fun noCustomOrder_activeFirst_thenConfiguredInOrder() {
        assertEquals(listOf("deepseek", "openai", "zhipu"), resolve())
    }

    @Test
    fun customOrder_isRespected_afterActive() {
        assertEquals(
            listOf("deepseek", "zhipu", "openai"),
            resolve(order = listOf("deepseek", "zhipu", "openai")),
        )
    }

    @Test
    fun disabledChannels_areSkipped() {
        assertEquals(
            listOf("deepseek", "zhipu"),
            resolve(disabled = setOf("openai")),
        )
        // 当前渠道被停用：它仍不在自动切换链里（用户手动选的当前渠道照常使用）
        assertEquals(
            listOf("openai", "zhipu"),
            resolve(active = "deepseek", disabled = setOf("deepseek")),
        )
    }

    @Test
    fun unknownOrDeletedIdsInStoredOrder_areIgnored() {
        assertEquals(
            listOf("deepseek", "openai", "zhipu"),
            resolve(order = listOf("old-relay", "openai", "deleted")),
        )
    }

    @Test
    fun activeNotInStoredOrder_isPrepended() {
        // 显式顺序只写了 zhipu：当前渠道被补到最前，没写进顺序的 openai 作为候选追加在后面
        assertEquals(
            listOf("deepseek", "zhipu", "openai"),
            resolve(order = listOf("zhipu")),
        )
    }

    @Test
    fun newChannelNotInStoredOrder_isAppendedAsCandidate() {
        assertEquals(
            listOf("deepseek", "openai", "zhipu", "moonshot"),
            resolve(
                configured = listOf("deepseek", "openai", "zhipu", "moonshot"),
                order = listOf("deepseek", "openai", "zhipu"),
            ),
        )
    }

    @Test
    fun duplicateOrderEntries_areDeduped() {
        val result = resolve(order = listOf("openai", "openai", "zhipu"))
        assertEquals(listOf("deepseek", "openai", "zhipu"), result)
        assertTrue(result.distinct().size == result.size)
    }
}
