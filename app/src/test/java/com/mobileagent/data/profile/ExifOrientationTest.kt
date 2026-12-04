package com.mobileagent.data.profile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * EXIF 方向 → 旋转/镜像（纯逻辑，不依赖 Android Graphics）。
 *
 * 修的问题：头像/封面重编码时清了元数据但没应用方向，竖拍照片上传后躺倒。
 * 这里锁定 1..8 全部取值的映射，防止以后改回"只重编码不转向"。
 */
class ExifOrientationTest {

    @Test
    fun normalAndUnknownAreIdentity() {
        assertTrue(ExifOrientation.transform(1).isIdentity) // ORIENTATION_NORMAL
        assertTrue(ExifOrientation.transform(0).isIdentity) // ORIENTATION_UNDEFINED
        assertTrue(ExifOrientation.transform(99).isIdentity) // 越界值按正向
    }

    @Test
    fun portraitPhoto_rotate90() {
        // 手机竖拍最常见：6 = 顺时针 90°
        val t = ExifOrientation.transform(6)
        assertEquals(90, t.rotationDegrees)
        assertFalse(t.flipHorizontal)
        assertFalse(t.flipVertical)
        assertFalse(t.isIdentity)
    }

    @Test
    fun rotate180And270() {
        assertEquals(180, ExifOrientation.transform(3).rotationDegrees)
        assertEquals(270, ExifOrientation.transform(8).rotationDegrees)
    }

    @Test
    fun pureMirrors() {
        val flipH = ExifOrientation.transform(2)
        assertEquals(0, flipH.rotationDegrees)
        assertTrue(flipH.flipHorizontal)
        assertFalse(flipH.flipVertical)

        val flipV = ExifOrientation.transform(4)
        assertEquals(0, flipV.rotationDegrees)
        assertFalse(flipV.flipHorizontal)
        assertTrue(flipV.flipVertical)
    }

    @Test
    fun diagonalMirrors() {
        // 5 = 主对角（转置）：转 90° + 水平镜像
        val transpose = ExifOrientation.transform(5)
        assertEquals(90, transpose.rotationDegrees)
        assertTrue(transpose.flipHorizontal)

        // 7 = 副对角：转 270° + 水平镜像
        val transverse = ExifOrientation.transform(7)
        assertEquals(270, transverse.rotationDegrees)
        assertTrue(transverse.flipHorizontal)
    }

    @Test
    fun identityFlagsForAllKnownOrientations() {
        // 2..8 都必须产生非恒等变换（防止某个取值被漏掉 → 图片躺倒/镜像）
        (2..8).forEach { orientation ->
            assertFalse("orientation=$orientation 应产生变换", ExifOrientation.transform(orientation).isIdentity)
        }
    }
}
