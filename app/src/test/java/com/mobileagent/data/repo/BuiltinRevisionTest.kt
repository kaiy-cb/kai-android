package com.mobileagent.data.repo

import com.mobileagent.data.repo.BuiltinRevision.Action
import org.junit.Assert.assertEquals
import org.junit.Test

/** 内置技能正文修订的决策（真 bug 回归测试）。 */
class BuiltinRevisionTest {

    private val h1 = BuiltinRevision.hash("第一版正文")
    private val h2 = BuiltinRevision.hash("第二版正文")
    private val edited = BuiltinRevision.hash("用户自己改过的正文")

    @Test
    fun installsWhenNeverSeen() {
        assertEquals(Action.INSERT, BuiltinRevision.decide(false, false, null, null, h1))
    }

    @Test
    fun refreshesUnmodifiedBuiltinWhenContentChanges() {
        // 关键修复：设备上还是第一版、记录也是第一版 → 可以安全刷新到第二版
        assertEquals(Action.REFRESH, BuiltinRevision.decide(true, true, h1, h1, h2))
    }

    @Test
    fun neverOverwritesUserEditedSkill() {
        // 用户把正文改过了（当前哈希 ≠ 我们记录的哈希）→ 不动
        assertEquals(Action.SKIP_EDITED, BuiltinRevision.decide(true, true, h1, edited, h2))
        // 用户自己导入的同名技能（非内置）→ 更不该动
        assertEquals(Action.SKIP_EDITED, BuiltinRevision.decide(true, false, null, edited, h2))
    }

    @Test
    fun doesNotResurrectDeletedSkill() {
        // 我们装过（有记录）、现在库里没有 → 用户删的，不许复活
        assertEquals(Action.SKIP_DELETED, BuiltinRevision.decide(false, false, h1, null, h2))
    }

    @Test
    fun upToDateWhenSameRevision() {
        assertEquals(Action.UP_TO_DATE, BuiltinRevision.decide(true, true, h2, h2, h2))
    }

    @Test
    fun unknownProvenanceIsLeftAloneOnce() {
        // 机制上线前装的（没有记录）：本次保守不动，只登记哈希；下一版起才能自动刷新
        assertEquals(Action.SKIP_EDITED, BuiltinRevision.decide(true, true, null, h1, h2))
    }

    @Test
    fun hashIgnoresWhitespaceAndLineEndingNoise() {
        assertEquals(BuiltinRevision.hash("abc"), BuiltinRevision.hash("  abc\r\n"))
        assertEquals(BuiltinRevision.hash("a\nb"), BuiltinRevision.hash("a\r\nb\n"))
    }

    @Test
    fun hashRoundTrip() {
        val map = mapOf("甲" to h1, "乙" to h2)
        assertEquals(map, BuiltinRevision.decodeHashes(BuiltinRevision.encodeHashes(map)))
        assertEquals(emptyMap<String, String>(), BuiltinRevision.decodeHashes(null))
    }
}
