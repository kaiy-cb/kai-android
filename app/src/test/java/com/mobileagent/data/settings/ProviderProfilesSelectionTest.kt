package com.mobileagent.data.settings

import com.mobileagent.llm.ModelInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * 聊天模型面板的"勾选筛选"纯逻辑（用户反馈：同步后只想保留常用的几个模型）。
 * 语义：未勾选（空列表）= 全部显示；勾选后只显示勾选的那些。
 */
class ProviderProfilesSelectionTest {

    private fun m(id: String) = ModelInfo(id = id, displayName = null, contextWindow = 4096)

    private val all = listOf(m("a"), m("b"), m("c"))

    @Test
    fun `empty selection keeps everything`() {
        val out = ProviderProfiles.applySelection(all, emptyList())
        assertEquals(listOf("a", "b", "c"), out.map { it.id })
        assertSame("空选择应直接返回原列表（零拷贝）", all, out)
    }

    @Test
    fun `selection filters and keeps original order`() {
        val out = ProviderProfiles.applySelection(all, listOf("c", "a"))
        assertEquals(listOf("a", "c"), out.map { it.id })
    }

    @Test
    fun `unknown ids are ignored`() {
        val out = ProviderProfiles.applySelection(all, listOf("a", "not-in-list"))
        assertEquals(listOf("a"), out.map { it.id })
    }

    @Test
    fun `duplicate ids in selection do not duplicate rows`() {
        val out = ProviderProfiles.applySelection(all, listOf("b", "b"))
        assertEquals(listOf("b"), out.map { it.id })
    }
}
