package com.mobileagent.tools.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** UI 截图对比（前端/设计稿验证）：容差、差异率、包围盒。 */
class ImageDiffTest {

    private val w = 10
    private val h = 10

    private fun img(color: Int) = IntArray(w * h) { color }

    @Test
    fun `identical images report no change`() {
        val r = ImageDiff.compare(img(0xFF112233.toInt()), img(0xFF112233.toInt()), w, h)
        assertFalse(r.hasChange)
        assertTrue(r.describe().contains("无差异"))
    }

    @Test
    fun `small noise within tolerance is ignored`() {
        val a = img(0xFF808080.toInt())
        val b = img(0xFF808085.toInt()) // 通道差 5 < 8
        assertFalse(ImageDiff.compare(a, b, w, h, tolerance = 8).hasChange)
    }

    @Test
    fun `changed area percentage and bbox are reported`() {
        val a = img(0xFF000000.toInt())
        val b = a.copyOf()
        // 改右下角 2x2 = 4 像素
        for (y in 8..9) for (x in 8..9) b[y * w + x] = 0xFFFFFFFF.toInt()
        val r = ImageDiff.compare(a, b, w, h, tolerance = 8)
        assertTrue(r.hasChange)
        assertEquals(4, r.changedPixels)
        assertEquals(4.0, r.changedPct, 0.001)
        assertEquals(8, r.left)
        assertEquals(8, r.top)
        assertEquals(9, r.right)
        assertEquals(9, r.bottom)
        assertTrue(r.describe().contains("x[8..9]"))
    }
}
