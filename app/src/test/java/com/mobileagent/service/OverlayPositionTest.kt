package com.mobileagent.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class OverlayPositionTest {

    @Test
    fun `window offset restores centered anchor`() {
        val pos = OverlayPositionMath.windowOffset(
            anchor = OverlayAnchor(0.5f, 0.5f),
            viewWidth = 400,
            viewHeight = 100,
            screenWidth = 1080,
            screenHeight = 1920,
            edgeMarginPx = 0,
        )

        assertEquals(0, pos.x)
        assertEquals(910, pos.y)
    }

    @Test
    fun `anchor round trip keeps dragged center`() {
        val before = OverlayAnchor(0.28f, 0.65f)
        val pos = OverlayPositionMath.windowOffset(
            anchor = before,
            viewWidth = 360,
            viewHeight = 120,
            screenWidth = 1080,
            screenHeight = 1920,
            edgeMarginPx = 12,
        )
        val after = OverlayPositionMath.anchor(
            windowX = pos.x,
            windowY = pos.y,
            viewWidth = 360,
            viewHeight = 120,
            screenWidth = 1080,
            screenHeight = 1920,
        )

        assertEquals(before.xFraction, after.xFraction, 0.002f)
        assertEquals(before.yFraction, after.yFraction, 0.002f)
    }

    @Test
    fun `drag offset is clamped inside visible screen`() {
        val clamped = OverlayPositionMath.clampWindowOffset(
            windowX = 900,
            windowY = -500,
            viewWidth = 300,
            viewHeight = 100,
            screenWidth = 1080,
            screenHeight = 1920,
            edgeMarginPx = 10,
        )

        assertEquals(380, clamped.x)
        assertEquals(10, clamped.y)
        assertNotEquals(900, clamped.x)
    }

    @Test
    fun `oversized view collapses range to screen center`() {
        val pos = OverlayPositionMath.windowOffset(
            anchor = OverlayAnchor(0f, 1f),
            viewWidth = 1400,
            viewHeight = 2200,
            screenWidth = 1080,
            screenHeight = 1920,
            edgeMarginPx = 10,
        )

        assertEquals(0, pos.x)
        assertEquals(-140, pos.y)
    }
}
