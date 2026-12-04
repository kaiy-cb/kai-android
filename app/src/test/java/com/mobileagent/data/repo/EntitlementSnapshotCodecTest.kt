package com.mobileagent.data.repo

import com.mobileagent.data.remote.KaiAccountClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 权益快照本地缓存（冷启动竞态修复，2026-11-04）。 */
class EntitlementSnapshotCodecTest {

    private val now = 1_800_000_000_000L

    private fun snapshot(ok: Boolean = true) = EntitlementRepository.Snapshot(
        plan = "pro",
        planExpires = "2026-12-31T00:00:00Z",
        features = mapOf(
            "expert_mode" to KaiAccountClient.EntFeature(ok = ok, reason = "", quotaLeft = 10, quotaLimit = 20),
            "multi_agent" to KaiAccountClient.EntFeature(ok = true, reason = "", quotaLeft = -1, quotaLimit = 0),
        ),
        fetchedAtMs = now,
        ttlMs = 300_000L,
    )

    @Test
    fun roundTripKeepsFeatures() {
        val decoded = EntitlementSnapshotCodec.decode(
            EntitlementSnapshotCodec.encode(snapshot(), now),
            now,
        )
        assertNotNull(decoded)
        assertEquals("pro", decoded!!.plan)
        assertEquals(2, decoded.features.size)
        assertTrue(decoded.features.getValue("expert_mode").ok)
        assertEquals(10, decoded.features.getValue("expert_mode").quotaLeft)
        // 载入时视为"现在"新鲜（后台再刷新覆盖）
        assertTrue(decoded.isFresh(now))
    }

    @Test
    fun brokenOrStaleCacheIsIgnored() {
        assertNull(EntitlementSnapshotCodec.decode(null, now))
        assertNull(EntitlementSnapshotCodec.decode("junk", now))
        assertNull(
            EntitlementSnapshotCodec.decode(
                EntitlementSnapshotCodec.encode(snapshot(), now - EntitlementSnapshotCodec.MAX_AGE_MS - 1),
                now,
            ),
        )
        val denied = EntitlementSnapshotCodec.decode(
            EntitlementSnapshotCodec.encode(snapshot(ok = false), now),
            now,
        )!!
        assertFalse(denied.features.getValue("expert_mode").ok)
    }
}
