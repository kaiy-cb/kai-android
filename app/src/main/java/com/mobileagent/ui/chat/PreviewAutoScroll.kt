package com.mobileagent.ui.chat

import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver

/**
 * 预览卡（聊天内网页 / 后台虚拟屏）**自动滚到底**的一次性闸门（2026-11-01 审计 P2-2）。
 *
 * 背景：两张预览卡都插在消息流末尾，卡片的 `onShown` 用来"首次出现时滚到底，让用户立刻看到"
 * （2026-10-30 真机反馈：不滚的话新 item 在屏幕外，用户以为没反应）。
 * 但卡片是 `LazyColumn` 的 item：滚出视口会被销毁、滚回来会**重新组合**，
 * 旧实现每次都触发 `onShown` → 列表被反复拽回底部，用户开着预览卡时根本没法往上翻历史。
 *
 * 现在的语义：**每个会话 + 每种卡片只自动滚动一次**（第一次出现时滚；之后不再打扰）。
 * - 按 `conversationId` 区分，切会话不会互相影响；
 * - 通过 [PreviewAutoScrollSaver] 存进 `rememberSaveable`：旋转屏幕/进程恢复后不会重复拽；
 * - 滚动没真正生效时（例如列表还没把新 item 计入 layout）调用 [release]，允许下次再试，
 *   避免"闸门消费了但画面没滚"导致首次体验丢失。
 *
 * 纯逻辑（不依赖 Compose 运行时），单测见 `PreviewAutoScrollTest`。
 */
internal class PreviewAutoScroll {

    /** 已自动滚动过的 "种类@会话" 键（顺序无关，只是便于快照/恢复）。 */
    private val consumed = LinkedHashSet<String>()

    /**
     * 判断这次是否应该自动滚到底，并**消费**这次机会。
     *
     * @return true = 第一次（应该滚）；false = 已经滚过，不要打扰用户。
     */
    fun shouldScroll(kind: String, conversationId: Long): Boolean = consumed.add(keyOf(kind, conversationId))

    /** 滚动实际没生效（列表布局还没就绪等）→ 退还这次机会，允许下次重试。 */
    fun release(kind: String, conversationId: Long) {
        consumed.remove(keyOf(kind, conversationId))
    }

    /** rememberSaveable 用的快照（List<String> 可进 Bundle）。 */
    fun snapshot(): List<String> = consumed.toList()

    companion object {
        /** 卡片种类 + 会话 → 闸门键。种类区分网页卡与虚拟屏卡（互不影响）。 */
        fun keyOf(kind: String, conversationId: Long): String = kind + "@" + conversationId

        /** 从快照恢复（旋转/进程恢复后继续"已经滚过"的判定）。 */
        fun restore(keys: List<String>): PreviewAutoScroll = PreviewAutoScroll().apply {
            consumed.addAll(keys.filter { it.isNotBlank() })
        }
    }
}

/**
 * `rememberSaveable` 用的 Saver：把闸门里已消费的键存成 `List<String>`。
 * 不存"状态"只存键，恢复后语义完全一致（见 [PreviewAutoScroll]）。
 */
internal val PreviewAutoScrollSaver: Saver<PreviewAutoScroll, Any> = listSaver(
    save = { it.snapshot() },
    restore = { PreviewAutoScroll.restore(it) },
)
