package com.mobileagent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * 欢迎页提示池：随机但**不能随机到不存在的能力**（每条都要是能照着念的真实能力）。
 */
class WelcomeTipsTest {

    @Test
    fun picksRequestedCountWithoutDuplicates() {
        val tips = WelcomeTips.pick(4, Random(1))
        assertEquals(4, tips.size)
        assertEquals("不能重复", 4, tips.toSet().size)
        assertTrue("不能有空条目", tips.all { it.isNotBlank() })
    }

    @Test
    fun differentSeedsGiveDifferentSets() {
        // 用户要求"每次进来不一样"（像游戏加载页），所以不同随机种子必须给出不同组合
        val a = WelcomeTips.pick(4, Random(1))
        val b = WelcomeTips.pick(4, Random(999))
        assertNotEquals(a, b)
    }

    @Test
    fun sameSeedIsStable() {
        // 同一次进入（同一个 remember）必须稳定，否则重组时会闪
        assertEquals(WelcomeTips.pick(4, Random(7)), WelcomeTips.pick(4, Random(7)))
    }

    @Test
    fun countIsClampedToPoolSize() {
        val all = WelcomeTips.pick(1000, Random(3))
        assertTrue("超过池子大小时给全部，而不是抛异常", all.isNotEmpty())
        assertEquals("不能有重复", all.size, all.toSet().size)
    }

    @Test
    fun zeroOrNegativeCountIsEmpty() {
        assertTrue(WelcomeTips.pick(0, Random(1)).isEmpty())
        assertTrue(WelcomeTips.pick(-3, Random(1)).isEmpty())
    }
}
