package com.mobileagent.agent

import com.mobileagent.data.repo.AgentPack
import com.mobileagent.data.repo.CloudPackStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 方法论上云的读取契约（2026-10-28 B 路）：
 * 云端内容包优先、缺失时用极短兜底、`<占位符>` 用运行时事实替换。
 *
 * 这三条是"断网/首登不打回任务"的底线，单独钉死，避免以后有人把兜底删掉。
 */
class CloudTextTest {

    @Test
    fun cloudPromptWinsWhenPackLoaded() {
        CloudPackStore.install(
            AgentPack(version = 1, prompts = mapOf("agent.converge" to "云端：第 <step> 步收口")),
        )
        try {
            assertEquals("云端：第 7 步收口", CloudText.text("agent.converge", "兜底", "step" to 7))
        } finally {
            CloudPackStore.clear()
        }
    }

    @Test
    fun fallsBackToShortCopyWhenPackMissing() {
        CloudPackStore.clear()
        assertEquals("兜底：第 3 次", CloudText.text("agent.converge", "兜底：第 <step> 次", "step" to 3))
    }

    @Test
    fun missingKeyFallsBackEvenWhenPackLoaded() {
        CloudPackStore.install(AgentPack(version = 1, prompts = mapOf("other.key" to "别的话术")))
        try {
            assertEquals("本地短兜底", CloudText.text("agent.converge", "本地短兜底"))
            assertTrue(CloudPackStore.prompt("agent.converge") == null)
        } finally {
            CloudPackStore.clear()
        }
    }

    @Test
    fun placeholdersWithoutValuesStayLiteral() {
        // 云端正文若写了客户端没提供的占位符：保留原文，不吞字、不抛异常（只影响可读性）。
        CloudPackStore.install(AgentPack(version = 1, prompts = mapOf("k" to "值 <unknown>")))
        try {
            assertEquals("值 <unknown>", CloudText.text("k", "兜底"))
        } finally {
            CloudPackStore.clear()
        }
    }
}
