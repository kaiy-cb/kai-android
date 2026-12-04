package com.mobileagent.ui.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 2026-11-01 审计 P2-2：预览卡（网页/后台虚拟屏）自动滚动必须**每个会话 + 每种卡片只做一次**。
 *
 * 旧行为：卡片是 LazyColumn item，滚出视口被销毁、滚回来重新组合 → `onShown` 再次触发
 * → `listState.scrollToItem(last)` 把用户正往上翻的历史又拽回底部。
 * 纯逻辑单测覆盖闸门语义，另加源码守卫确认两张卡都接了这个闸门（而不是退回无条件滚动）。
 */
class PreviewAutoScrollTest {

    @Test
    fun `first time scrolls then never again for same kind and conversation`() {
        val gate = PreviewAutoScroll()
        assertTrue("第一次出现必须滚到卡片", gate.shouldScroll("browser", 7L))
        assertFalse("同会话再重新组合不能把用户拽回底部", gate.shouldScroll("browser", 7L))
        assertFalse(gate.shouldScroll("browser", 7L))
    }

    @Test
    fun `kinds and conversations are independent`() {
        val gate = PreviewAutoScroll()
        assertTrue(gate.shouldScroll("browser", 7L))
        assertTrue("虚拟屏卡与网页卡互不影响", gate.shouldScroll("backdisplay", 7L))
        assertTrue("换会话后第一次出现仍应自动滚", gate.shouldScroll("browser", 8L))
        assertFalse(gate.shouldScroll("backdisplay", 7L))
        assertFalse(gate.shouldScroll("browser", 8L))
        assertTrue(gate.shouldScroll("browser", 0L))
    }

    @Test
    fun `release allows a retry when scrolling did not actually happen`() {
        val gate = PreviewAutoScroll()
        assertTrue(gate.shouldScroll("backdisplay", 3L))
        // 列表还没把 item 计入 layout（total=0）→ 退还机会
        gate.release("backdisplay", 3L)
        assertTrue("没滚成时下次还能再试，不能丢首次体验", gate.shouldScroll("backdisplay", 3L))
        assertFalse(gate.shouldScroll("backdisplay", 3L))
    }

    @Test
    fun `snapshot restore keeps consumed state after rotation`() {
        val gate = PreviewAutoScroll()
        gate.shouldScroll("browser", 5L)
        val restored = PreviewAutoScroll.restore(gate.snapshot())
        assertFalse("旋转/进程恢复后不能重复拽回底部", restored.shouldScroll("browser", 5L))
        assertTrue(restored.shouldScroll("backdisplay", 5L))
        assertTrue(restored.shouldScroll("browser", 6L))
    }

    @Test
    fun `restore ignores blank keys`() {
        val restored = PreviewAutoScroll.restore(listOf("", "browser@9"))
        assertFalse(restored.shouldScroll("browser", 9L))
        assertTrue(restored.shouldScroll("browser", 10L))
    }

    // ── 接线守卫：两张卡都必须走 scrollToPreviewOnce(kind)，且 kind 不串 ──────────

    @Test
    fun `chat screen wires one shot auto scroll for both preview cards`() {
        val src = source("ui/chat/ChatScreen.kt")
        assertTrue("ChatScreen 必须持有一次性闸门", src.contains("PreviewAutoScrollSaver"))
        assertTrue(
            "网页卡必须用独立 kind 触发一次性滚动",
            src.contains("scrollToPreviewOnce(\"browser\")"),
        )
        assertTrue(
            "虚拟屏卡必须用独立 kind 触发一次性滚动",
            src.contains("scrollToPreviewOnce(\"backdisplay\")"),
        )
        assertFalse(
            "不能再把 onShown 直接接到无条件滚动（旧实现会把历史反复拽到底）",
            src.contains("onShown = scrollToPreview,"),
        )
    }

    private fun source(rel: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/$rel"),
            File("app/src/main/java/com/mobileagent/$rel"),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到 $rel（工作目录=${File(".").absolutePath}）", found != null)
        return found!!.readText()
    }
}
