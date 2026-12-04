package com.mobileagent.data.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 头像/背景裁剪与采样规则（纯逻辑，不依赖 Android）。 */
class ProfileImageSpecTest {

    @Test
    fun centerCrop_wideImage_cropsLeftRight() {
        // 4000x2000（2:1）压到头像 1:1 → 中间裁 2000x2000
        val rect = ProfileImageSpec.centerCropRect(4000, 2000, 512, 512)
        assertEquals(1000, rect[0])
        assertEquals(0, rect[1])
        assertEquals(2000, rect[2])
        assertEquals(2000, rect[3])
    }

    @Test
    fun centerCrop_tallImage_cropsTopBottom() {
        // 1000x3000 压到背景 16:9 → 中间裁 1000x562/563
        val rect = ProfileImageSpec.centerCropRect(1000, 3000, 1200, 675)
        assertEquals(0, rect[0])
        assertTrue(rect[1] > 0)
        assertEquals(1000, rect[2])
        assertTrue(rect[3] in 562..563)
    }

    @Test
    fun inSampleSize_reducesLargeImages() {
        assertEquals(1, ProfileImageSpec.inSampleSize(800, 600, 512))
        assertEquals(2, ProfileImageSpec.inSampleSize(1600, 1200, 512))
        assertEquals(4, ProfileImageSpec.inSampleSize(4000, 3000, 512))
    }

    @Test
    fun centerCrop_invalidSize_fallsBackToFullImage() {
        val rect = ProfileImageSpec.centerCropRect(0, 0, 512, 512)
        assertEquals(0, rect[0])
        assertEquals(0, rect[1])
        assertEquals(1, rect[2])
        assertEquals(1, rect[3])
    }
}
