package com.mobileagent.service

import kotlin.math.roundToInt

/** 浮层中心点在屏幕上的相对位置；0..1，旋转或分辨率变化后仍能恢复到相近位置。 */
internal data class OverlayAnchor(val xFraction: Float, val yFraction: Float)

/**
 * 窗口参数坐标：x 是相对屏幕水平中心的偏移，y 是从屏幕顶部算起的偏移。
 * 与当前 OverlayController 使用的 TOP|CENTER_HORIZONTAL gravity 对齐。
 */
internal data class OverlayWindowOffset(val x: Int, val y: Int)

/** 浮层拖动位置的纯计算，单独抽出便于 JVM 单测。 */
internal object OverlayPositionMath {

    fun anchor(
        windowX: Int,
        windowY: Int,
        viewWidth: Int,
        viewHeight: Int,
        screenWidth: Int,
        screenHeight: Int,
    ): OverlayAnchor {
        val sw = screenWidth.coerceAtLeast(1)
        val sh = screenHeight.coerceAtLeast(1)
        val centerX = sw / 2f + windowX
        val centerY = windowY + viewHeight.coerceAtLeast(1) / 2f
        return OverlayAnchor(
            xFraction = (centerX / sw).coerceIn(0f, 1f),
            yFraction = (centerY / sh).coerceIn(0f, 1f),
        )
    }

    fun windowOffset(
        anchor: OverlayAnchor,
        viewWidth: Int,
        viewHeight: Int,
        screenWidth: Int,
        screenHeight: Int,
        edgeMarginPx: Int,
    ): OverlayWindowOffset {
        val sw = screenWidth.coerceAtLeast(1)
        val sh = screenHeight.coerceAtLeast(1)
        val width = viewWidth.coerceAtLeast(1)
        val height = viewHeight.coerceAtLeast(1)
        val margin = edgeMarginPx.coerceAtLeast(0)

        val minCenterX = width / 2f + margin
        val maxCenterX = sw - width / 2f - margin
        val minCenterY = height / 2f + margin
        val maxCenterY = sh - height / 2f - margin

        val centerX = clamp((anchor.xFraction.coerceIn(0f, 1f) * sw), minCenterX, maxCenterX)
        val centerY = clamp((anchor.yFraction.coerceIn(0f, 1f) * sh), minCenterY, maxCenterY)
        return OverlayWindowOffset(
            x = (centerX - sw / 2f).roundToInt(),
            y = (centerY - height / 2f).roundToInt(),
        )
    }

    fun clampWindowOffset(
        windowX: Int,
        windowY: Int,
        viewWidth: Int,
        viewHeight: Int,
        screenWidth: Int,
        screenHeight: Int,
        edgeMarginPx: Int,
    ): OverlayWindowOffset {
        val current = anchor(windowX, windowY, viewWidth, viewHeight, screenWidth, screenHeight)
        return windowOffset(current, viewWidth, viewHeight, screenWidth, screenHeight, edgeMarginPx)
    }

    /**
     * 视图比屏幕还大时（极大字号/异常 ROM），把可用区间折叠到屏幕中心，
     * 避免 min > max 后出现反向坐标。
     */
    private fun clamp(value: Float, min: Float, max: Float): Float =
        if (max >= min) value.coerceIn(min, max) else (min + max) / 2f
}
