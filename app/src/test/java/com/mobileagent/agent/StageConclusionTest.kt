package com.mobileagent.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 阶段收口后必须给结论（不要过程话）。 */
class StageConclusionTest {

    @Test
    fun `progress only text is detected`() {
        assertTrue(StageConclusion.looksLikeProgressOnly("先把证据归档并推进第 2 步。"))
        assertTrue(StageConclusion.looksLikeProgressOnly("Redoing the greps and probing root again."))
        assertTrue(StageConclusion.looksLikeProgressOnly(""))
    }

    @Test
    fun `conclusion text is accepted`() {
        assertFalse(StageConclusion.looksLikeProgressOnly("结论：该 APK 未加固，6 个明文 dex + 无壳 so。"))
        assertFalse(StageConclusion.looksLikeProgressOnly("Conclusion: the app is not packed."))
        // 长报告即使含"继续"也不强推（避免多花一次调用）
        assertFalse(StageConclusion.looksLikeProgressOnly("结论在最后。".repeat(120) + "继续"))
    }

    @Test
    fun `agent loop nudges once after stage close`() {
        val src = listOf(
            File("src/main/java/com/mobileagent/agent/AgentLoop.kt"),
            File("app/src/main/java/com/mobileagent/agent/AgentLoop.kt"),
        ).firstOrNull { it.isFile }?.readText() ?: error("找不到 AgentLoop.kt")
        assertTrue(src.contains("StageConclusion.looksLikeProgressOnly(assistantText)"))
        assertTrue(src.contains("阶段预算已到：已要求直接给最终结论"))
        assertTrue(src.contains("stageConclusionNudges"))
    }
}
