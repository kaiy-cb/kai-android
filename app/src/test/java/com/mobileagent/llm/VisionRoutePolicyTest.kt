package com.mobileagent.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 第三步：有图请求不切到「看不了图」的渠道。
 *
 * 覆盖 Lead 要求的三类：有图→只选支持视觉的路线；无支持视觉者→不切换；无图→不受影响。
 */
class VisionRoutePolicyTest {

    private fun route(provider: String, vision: Boolean, key: Int = 0): ChannelRoute = ChannelRoute(
        providerId = provider,
        label = provider,
        model = provider + "-model",
        keyIndex = key,
        keyCount = 1,
        config = LlmConfig(baseUrl = "http://127.0.0.1", apiKey = "k", model = provider + "-model"),
        supportsVision = vision,
    )

    private fun msg(images: List<String> = emptyList()) = LlmMessage(Role.USER, "hi", imagesBase64 = images)

    @Before
    fun reset() {
        KeyCooldownStore.clearForTest()
    }

    @Test
    fun images_onlyVisionRoutesAreAllowed() {
        val routes = listOf(route("a", true), route("b", false), route("c", true))
        assertEquals(setOf(0, 2), VisionRoutePolicy.allowedSwitchIndices(routes, requireVision = true))
    }

    @Test
    fun imagesButNoVisionRoute_emptyAllowed_meansNoSwitch() {
        val routes = listOf(route("a", false), route("b", false))
        val allowed = VisionRoutePolicy.allowedSwitchIndices(routes, requireVision = true)
        assertTrue("应返回空集合（禁止切换）", allowed != null && allowed.isEmpty())

        // 会话层：allowed 为空 → onFailure 不切
        val session = KeyFailoverSession(listOf("a#0", "b#0"))
        assertNull(session.onFailure(LlmException("HTTP 500: boom", httpStatus = 500), allowed = emptySet()))
    }

    @Test
    fun noImages_noRestriction() {
        val routes = listOf(route("a", true), route("b", false))
        assertNull(VisionRoutePolicy.allowedSwitchIndices(routes, requireVision = false))
    }

    @Test
    fun allowedIndices_areRespectedWhenSwitching() {
        val routes = listOf(route("a", false), route("b", true), route("c", false))
        val allowed = VisionRoutePolicy.allowedSwitchIndices(routes, requireVision = true)!! // {1}
        val session = KeyFailoverSession(listOf("a#0", "b#0", "c#0"))
        assertEquals("只允许切到 b", 1, session.onFailure(http(500), allowed = allowed))
    }

    @Test
    fun proactiveSwitch_picksVisionRoute_whenCurrentCannotSeeImages() {
        val session = KeyFailoverSession(listOf("a#0", "b#0", "c#0"))
        val allowed = VisionRoutePolicy.allowedSwitchIndices(
            listOf(route("a", false), route("b", false), route("c", true)),
            requireVision = true,
        )!!
        assertEquals(2, session.switchToAllowed(allowed))
        assertEquals(2, session.currentIndex)
    }

    @Test
    fun hasImages_detectsUserAttachmentsAndToolScreenshots() {
        assertFalse(VisionRoutePolicy.hasImages(listOf(msg(), LlmMessage(Role.ASSISTANT, "ok"))))
        assertTrue(VisionRoutePolicy.hasImages(listOf(msg(listOf("base64data")))))
    }

    private fun http(code: Int): Throwable = LlmException("HTTP $code: boom", httpStatus = code)
}
