package com.mobileagent.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelHeuristicsTest {

    private fun models(vararg ids: String) = ids.map { ModelInfo(it, nonChat = !ModelHeuristics.isChatModel(it)) }

    @Test
    fun `filters out non chat models`() {
        assertFalse(ModelHeuristics.isChatModel("mock-embedding-v3"))
        assertFalse(ModelHeuristics.isChatModel("mock-whisper-large"))
        assertFalse(ModelHeuristics.isChatModel("mock-tts-1"))
        assertFalse(ModelHeuristics.isChatModel("mock-rerank-v2"))
        assertTrue(ModelHeuristics.isChatModel("mock-chat-3.5"))
        assertTrue(ModelHeuristics.isChatModel("deepseek-v4-pro"))
        assertTrue(ModelHeuristics.isChatModel("glm-5.3"))
    }

    @Test
    fun `parses version numbers and strips params and dates`() {
        assertEquals(listOf(5, 3), ModelHeuristics.versionScore("glm-5.3"))
        assertEquals(listOf(4, 6), ModelHeuristics.versionScore("glm-4.6"))
        assertEquals(listOf(4), ModelHeuristics.versionScore("deepseek-v4-pro"))
        assertEquals(listOf(3, 2), ModelHeuristics.versionScore("deepseek-v3.2"))
        // 720 亿参数量不应被当作版本号；日期段也应被剥离
        assertEquals(emptyList<Int>(), ModelHeuristics.versionScore("mock-chat-72b-instruct"))
        assertEquals(listOf(2), ModelHeuristics.versionScore("kimi-k2-0905-preview"))
    }

    @Test
    fun `picks newest chat model from mock list`() {
        val picked = ModelHeuristics.pickLatest(
            models(
                "mock-chat-3.5",
                "mock-chat-4.6-latest",
                "mock-reasoner-4.6",
                "mock-embedding-v3",
                "mock-whisper-large",
                "mock-tts-1",
                "mock-rerank-v2",
                "mock-chat-72b-instruct",
            ),
        )
        assertEquals("mock-chat-4.6-latest", picked?.id)
    }

    @Test
    fun `latest keyword boosts over higher plain version`() {
        val picked = ModelHeuristics.pickLatest(models("glm-5.3", "glm-4.6-latest"))
        assertEquals("glm-4.6-latest", picked?.id)
    }

    @Test
    fun `prefers shorter flagship name on equal version`() {
        val picked = ModelHeuristics.pickLatest(models("glm-5.3-flashx", "glm-5.3-flash", "glm-5.3"))
        assertEquals("glm-5.3", picked?.id)
    }

    @Test
    fun `preview is ranked below stable of same version`() {
        val picked = ModelHeuristics.pickLatest(models("qwen3-max-preview", "qwen3-max"))
        assertEquals("qwen3-max", picked?.id)
    }

    @Test
    fun `returns null when only non chat models`() {
        assertEquals(null, ModelHeuristics.pickLatest(models("text-embedding-3", "whisper-1")))
    }

    @Test
    fun `ranked puts chat models first and non chat last`() {
        val ranked = ModelHeuristics.ranked(
            models("mock-embedding-v3", "mock-chat-3.5", "mock-chat-4.6-latest"),
        )
        assertEquals("mock-chat-4.6-latest", ranked.first().id)
        assertEquals("mock-embedding-v3", ranked.last().id)
    }
}
