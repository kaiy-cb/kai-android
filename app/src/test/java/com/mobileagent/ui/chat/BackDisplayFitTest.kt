package com.mobileagent.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 2026-11-01：虚拟屏画面在画框内等比适配（横屏不裁切、竖屏不溢出），
 * 以及"放大查看"大尺寸弹窗的外框尺寸计算（P1-3：原 AlertDialog 窄，横屏放大反而更小）。
 */
class BackDisplayFitTest {

    @Test
    fun `landscape fits into available box keeping aspect`() {
        val (w, h) = fitPreviewSize(1000f, 500f, 16f / 9f)
        assertEquals(888.9f, w, 0.2f)
        assertEquals(500f, h, 0.2f)
        assertEquals(16f / 9f, w / h, 0.01f)
    }

    @Test
    fun `portrait fits into available box keeping aspect`() {
        val (w, h) = fitPreviewSize(1000f, 500f, 9f / 16f)
        assertEquals(281.25f, w, 0.2f)
        assertEquals(500f, h, 0.2f)
        assertEquals(9f / 16f, w / h, 0.01f)
    }

    // ── 放大弹窗外框（enlargedDialogFrame）────────────────────────────────────

    @Test
    fun `enlarged dialog uses 92 percent width and caps height on portrait phone`() {
        // 360×800dp 普通手机：宽 331.2dp；高 = min(800×0.72, 560) = 560（比旧弹窗 420dp 更大）
        val (w, h) = enlargedDialogFrame(360f, 800f)
        assertEquals(331.2f, w, 0.1f)
        assertEquals(560f, h, 0.1f)
        assertEquals(ENLARGED_DIALOG_MAX_HEIGHT_DP, h, 0.01f)
    }

    @Test
    fun `enlarged dialog on landscape device is much wider than old alert dialog`() {
        // 800×360dp 横屏手机：宽 736dp，高 min(259.2, 560) = 259.2dp（高度不再被固定 420dp 浪费）
        val (w, h) = enlargedDialogFrame(800f, 360f)
        assertEquals(736f, w, 0.1f)
        assertEquals(259.2f, h, 0.1f)
        assertTrue("横屏弹窗应比聊天卡宽得多（旧 AlertDialog 受平台宽度限制）", w > 720f)
    }

    @Test
    fun `enlarged dialog still usable on extremely narrow screen`() {
        // 极窄（分屏/小屏）：200×320dp → 184×230.4dp，不出现负数/溢出
        val (w, h) = enlargedDialogFrame(200f, 320f)
        assertEquals(184f, w, 0.1f)
        assertEquals(230.4f, h, 0.1f)
        assertTrue(w in 0f..200f)
        assertTrue(h in 0f..320f)
    }

    @Test
    fun `enlarged dialog caps height on big screen`() {
        // 大屏/平板：1280×800 → 宽 1177.6dp，高仍封顶 560dp（不做成整屏弹窗）
        val (w, h) = enlargedDialogFrame(1280f, 800f)
        assertEquals(1177.6f, w, 0.1f)
        assertEquals(ENLARGED_DIALOG_MAX_HEIGHT_DP, h, 0.01f)
    }

    @Test
    fun `enlarged dialog handles non positive and non finite screen sizes`() {
        assertEquals(0f to 0f, enlargedDialogFrame(0f, 800f))
        assertEquals(0f to 0f, enlargedDialogFrame(360f, 0f))
        assertEquals(0f to 0f, enlargedDialogFrame(Float.NaN, 800f))
        assertEquals(0f to 0f, enlargedDialogFrame(360f, Float.POSITIVE_INFINITY))
    }

    @Test
    fun `enlarged dialog portrait never smaller than old fixed 420dp content`() {
        // 旧弹窗内容固定 420dp 高、宽度受 AlertDialog 限制；新外框在普通竖屏手机上应明显更大。
        val (w, h) = enlargedDialogFrame(360f, 800f)
        assertTrue("竖屏宽度应大于旧弹窗（≈屏宽-96dp）", w > 300f)
        assertTrue("竖屏高度应大于旧固定 420dp", h > 420f)
    }

    // ── 接线守卫：别再退回 AlertDialog / 固定 420dp ──────────────────────────

    @Test
    fun `enlarged dialog stays wired with platform width free Dialog`() {
        val src = source("ui/chat/BackDisplayCard.kt")
        assertTrue(
            "放大弹窗必须用大尺寸 Dialog（usePlatformDefaultWidth=false），否则横屏又会被窄框限制",
            src.contains("DialogProperties(usePlatformDefaultWidth = false)"),
        )
        assertTrue("弹窗外框尺寸必须走纯函数 enlargedDialogFrame", src.contains("enlargedDialogFrame("))
        assertFalse(
            "不能再回到 AlertDialog + 固定 420dp 内容高（横屏放大会比聊天卡还小）",
            src.contains(".height(420.dp)"),
        )
    }

    private fun source(rel: String): String {
        val candidates = listOf(
            File("src/main/java/com/mobileagent/$rel"),
            File("app/src/main/java/com/mobileagent/$rel"),
        )
        val found = candidates.firstOrNull { it.isFile }
        assertTrue("找不到 $rel（工作目录=${File(".").absolutePath}）", found != null)
        return found!!.readText()
    }
}
