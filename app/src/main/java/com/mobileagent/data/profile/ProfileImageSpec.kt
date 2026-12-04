package com.mobileagent.data.profile

/**
 * 头像/背景的尺寸与裁剪规则（纯逻辑，可单测）。
 *
 * - 头像：正方形，输出 512x512；
 * - 背景名片：16:9 横幅，输出 1200x675。
 * 上传前一律重编码为 JPEG → 顺带去掉 EXIF/GPS 等元数据。
 */
object ProfileImageSpec {
    const val AVATAR_SIZE = 512
    const val BACKGROUND_WIDTH = 1200
    const val BACKGROUND_HEIGHT = 675

    /** 居中裁剪区域（x, y, w, h）。 */
    fun centerCropRect(srcWidth: Int, srcHeight: Int, targetWidth: Int, targetHeight: Int): IntArray {
        if (srcWidth <= 0 || srcHeight <= 0 || targetWidth <= 0 || targetHeight <= 0) {
            return intArrayOf(0, 0, srcWidth.coerceAtLeast(1), srcHeight.coerceAtLeast(1))
        }
        val srcAspect = srcWidth.toDouble() / srcHeight
        val targetAspect = targetWidth.toDouble() / targetHeight
        return if (srcAspect > targetAspect) {
            // 源更宽：裁左右
            val cropW = (srcHeight * targetAspect).toInt().coerceAtLeast(1)
            intArrayOf((srcWidth - cropW) / 2, 0, cropW, srcHeight)
        } else {
            // 源更高：裁上下
            val cropH = (srcWidth / targetAspect).toInt().coerceAtLeast(1)
            intArrayOf(0, (srcHeight - cropH) / 2, srcWidth, cropH)
        }
    }

    /** 解码采样率：把长边压到 targetMax 附近，避免把整张原图读进内存。 */
    fun inSampleSize(srcWidth: Int, srcHeight: Int, targetMax: Int): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || targetMax <= 0) return 1
        var sample = 1
        var longSide = maxOf(srcWidth, srcHeight)
        while (longSide / 2 >= targetMax) {
            longSide /= 2
            sample *= 2
        }
        return sample
    }
}
