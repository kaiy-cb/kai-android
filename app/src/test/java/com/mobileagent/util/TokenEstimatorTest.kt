package com.mobileagent.util

import com.mobileagent.llm.LlmMessage
import com.mobileagent.llm.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenEstimatorTest {

    @Test
    fun `ascii uses four chars per token`() {
        assertEquals(3, TokenEstimator.estimate("abcdefghijkl")) // 12/4 = 3
    }

    @Test
    fun `cjk counts one token per char`() {
        assertEquals(4, TokenEstimator.estimate("你好世界"))
    }

    @Test
    fun `mixed text sums both`() {
        // 4 个汉字 + 8 个 ASCII 字符 = 4 + 2 = 6
        assertEquals(6, TokenEstimator.estimate("你好世界abcdefgh"))
    }

    @Test
    fun `empty is zero`() {
        assertEquals(0, TokenEstimator.estimate(""))
    }

    @Test
    fun `messages add per-message overhead`() {
        val single = TokenEstimator.estimateMessages(listOf(LlmMessage(Role.USER, "你好")))
        assertTrue(single >= 4 + 2)
        val withTool = TokenEstimator.estimateMessages(
            listOf(
                LlmMessage(Role.USER, "hi"),
                LlmMessage(Role.ASSISTANT, null, toolCalls = listOf(com.mobileagent.llm.LlmToolCall("1", "tap", """{"element_id":3}"""))),
            ),
        )
        assertTrue(withTool > single)
    }
}
