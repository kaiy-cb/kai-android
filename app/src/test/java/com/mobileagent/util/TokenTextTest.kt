package com.mobileagent.util

import org.junit.Assert.assertEquals
import org.junit.Test

/** 上下文窗口数字展示（千分位）——2026-11-08 用户真机反馈"1048576 和 131072 看着对不上"。 */
class TokenTextTest {

    @Test
    fun formatsThousandsSeparators() {
        assertEquals("0", TokenText.format(0))
        assertEquals("9", TokenText.format(9))
        assertEquals("999", TokenText.format(999))
        assertEquals("1,000", TokenText.format(1_000))
        assertEquals("65,536", TokenText.format(65_536))
        assertEquals("131,072", TokenText.format(131_072))
        assertEquals("1,048,576", TokenText.format(1_048_576))
    }

    @Test
    fun keepsNonPositiveValuesRaw() {
        assertEquals("-1", TokenText.format(-1))
    }
}
