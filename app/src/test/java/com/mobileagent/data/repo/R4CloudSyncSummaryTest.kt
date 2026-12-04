package com.mobileagent.data.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R4 复审修复的纯逻辑单测：
 * 1) 会话快照提交的 expectedRev（cloudId 换新后必须 0，否则 409 永久失败）；
 * 2) 删除消息是否让压缩摘要失效（摘要里含已删内容时必须清）。
 */
class R4CloudSyncSummaryTest {

    // ---------------- expectedRevForSync：三个分支 + 换新覆盖 ----------------

    @Test
    fun `reassigned cloud id always expects rev zero`() {
        // 双方修改/云端已删/老账本升级 → 分配了新 cloudId，云端没有记录，currentRev=0
        assertEquals(0, CloudSyncRules.expectedRevForSync(cloudIdReassigned = true, remoteRev = 7, lastRev = 5))
        assertEquals(0, CloudSyncRules.expectedRevForSync(cloudIdReassigned = true, remoteRev = null, lastRev = 5))
        assertEquals(0, CloudSyncRules.expectedRevForSync(cloudIdReassigned = true, remoteRev = 7, lastRev = -1))
    }

    @Test
    fun `not reassigned prefers remote rev from this pull page`() {
        // 全量/增量 page 里带回了该条 → CAS 用它的 rev
        assertEquals(7, CloudSyncRules.expectedRevForSync(false, remoteRev = 7, lastRev = 5))
        assertEquals(9, CloudSyncRules.expectedRevForSync(false, remoteRev = 9, lastRev = -1))
    }

    @Test
    fun `not reassigned and remote absent falls back to last rev`() {
        // 增量拉没返回该条（云端未变）→ 用上次成功提交的 rev
        assertEquals(5, CloudSyncRules.expectedRevForSync(false, remoteRev = null, lastRev = 5))
        assertEquals(0, CloudSyncRules.expectedRevForSync(false, remoteRev = null, lastRev = 0))
    }

    @Test
    fun `brand new local conversation expects rev zero`() {
        // 首次上传：lastRev=-1（从未同步）→ 0，不能被 coerceAtLeast 成负数
        assertEquals(0, CloudSyncRules.expectedRevForSync(false, remoteRev = null, lastRev = -1))
    }

    // ---------------- 摘要失效判定 ----------------

    @Test
    fun `deleting within summary coverage invalidates summary`() {
        assertTrue("删第一条用户消息就覆盖了摘要 → 必须清", SummaryInvalidation.shouldClear(10L, 1L))
        assertTrue("删除起点正好等于摘要覆盖的末条 → 必须清", SummaryInvalidation.shouldClear(10L, 10L))
        assertTrue(SummaryInvalidation.shouldClear(10L, 5L))
    }

    @Test
    fun `deleting after summary coverage keeps summary`() {
        assertFalse("删除范围全在摘要之后 → 摘要仍有效", SummaryInvalidation.shouldClear(10L, 11L))
        assertFalse(SummaryInvalidation.shouldClear(10L, 99L))
    }

    @Test
    fun `no summary or invalid ids never invalidate`() {
        assertFalse(SummaryInvalidation.shouldClear(0L, 1L))
        assertFalse(SummaryInvalidation.shouldClear(10L, 0L))
        assertFalse(SummaryInvalidation.shouldClear(-1L, 1L))
    }
}
