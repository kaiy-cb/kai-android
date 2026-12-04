package com.mobileagent.llm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "这个模型能不能看图"——决定要不要把截图发过去。
 *
 * 真问题：以前不读 `input_modalities`，于是给纯文本模型附图 → 上游 400；
 * 而**能看图的模型也永远看不到屏幕**（agent 是瞎的）。
 */
class VisionSupportTest {

    @Test
    fun officialDeclarationWins() {
        // 官方说能看 → 能看
        assertTrue(ModelCapabilities.supportsVision("whatever-model", listOf("text", "image")))
        // 官方明确只声明 text → **不能看**（这个否定是可信的，比启发式可靠）
        assertFalse(ModelCapabilities.supportsVision("gpt-4o", listOf("text")))
    }

    @Test
    fun declarationIsCaseInsensitive() {
        assertTrue(ModelCapabilities.supportsVision("m", listOf("Text", "IMAGE")))
    }

    @Test
    fun fallsBackToFamilyHeuristicsWhenUndeclared() {
        assertTrue("gpt-4o 是已知带视觉的", ModelCapabilities.supportsVision("gpt-4o"))
        assertTrue(ModelCapabilities.supportsVision("claude-sonnet-4"))
        assertTrue(ModelCapabilities.supportsVision("gemini-2.5-pro"))
        assertTrue(ModelCapabilities.supportsVision("qwen2.5-vl-7b"))
    }

    @Test
    fun unknownModelsDefaultToNoVision() {
        // 保守：猜错"能看"会给上游发图导致 400；猜错"不能看"只是少发一张图（可接受的降级）
        assertFalse(ModelCapabilities.supportsVision("some-random-model"))
        assertFalse(ModelCapabilities.supportsVision("text-embedding-3-large"))
        assertFalse(ModelCapabilities.supportsVision("gpt-3.5-turbo"))
    }

    @Test
    fun modelInfoExposesDeclaredVision() {
        val withImage = ModelInfo(id = "m", inputModalities = listOf("text", "image"))
        val textOnly = ModelInfo(id = "m", inputModalities = listOf("text"))
        val unknown = ModelInfo(id = "m")
        assertTrue(withImage.declaresVision)
        assertFalse(textOnly.declaresVision)
        assertFalse("没声明不等于能看", unknown.declaresVision)
    }
}
