package com.mobileagent.data.repo

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-11-05 用户反馈两个 bug 的共同根因回归：
 * 「上次请求实际用量」（promptTokens）是**某一次历史请求**的体积。压缩会把历史换成
 * 摘要 + 一小段尾窗（体积显著变小），压缩之前的用量已经不代表当前上下文：
 *  - 继续显示它 → 「压缩完占用还是 100%」；
 *  - 继续拿它判断 → 「旧话题已经 80% 却不压缩」（实际早已不大）。
 *
 * 判断依据：压缩完成会写一条持久提示（`CompactionNotice`）。提示 id 比用量消息 id 新
 * 就说明中间发生过压缩 → 过期。
 */
class ContextUsageFreshnessTest {

    @Test
    fun usageRecordedBeforeCompactionIsStale() {
        // 用量记录在消息 10，压缩提示在消息 11 → 用量是压缩前的，作废
        assertTrue(ContextUsageFreshness.isStale(lastUsageMessageId = 10, lastCompactionMessageId = 11))
        assertTrue(ContextUsageFreshness.isStale(lastUsageMessageId = 10, lastCompactionMessageId = 99))
    }

    @Test
    fun usageRecordedAfterCompactionIsFresh() {
        // 压缩提示在消息 10，之后的新请求把用量记到消息 12 → 有效
        assertFalse(ContextUsageFreshness.isStale(lastUsageMessageId = 12, lastCompactionMessageId = 10))
        assertFalse(ContextUsageFreshness.isStale(lastUsageMessageId = 10, lastCompactionMessageId = 10))
    }

    @Test
    fun neverCompactedIsNeverStale() {
        assertFalse(ContextUsageFreshness.isStale(lastUsageMessageId = 42, lastCompactionMessageId = 0))
    }

    @Test
    fun noUsageRecordIsNeverStale() {
        // 从没上报过 usage（有的中转渠道不返回）→ 没有"过期"一说，走本地估算
        assertFalse(ContextUsageFreshness.isStale(lastUsageMessageId = 0, lastCompactionMessageId = 5))
        assertFalse(ContextUsageFreshness.isStale(lastUsageMessageId = -1, lastCompactionMessageId = 5))
    }

    @Test
    fun snapshotShapeHoldsRawAndStaleFlag() {
        // data class 语义：raw 保留原值，由消费方结合 stale 决定用不用（界面详情要显示原值）
        val snapshot = PromptUsageSnapshot(lastPromptTokens = 100_000, staleAfterCompaction = true)
        assertTrue(snapshot.staleAfterCompaction)
        org.junit.Assert.assertEquals(100_000, snapshot.lastPromptTokens)
        assertNull(PromptUsageSnapshot(null, false).lastPromptTokens)
    }
}
