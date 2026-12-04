package com.mobileagent.data.profile

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * 图片压缩：读 EXIF 方向 → 按方向旋转/镜像 → 解码采样 → 居中裁剪 → 缩放 → JPEG 重编码。
 *
 * 重编码会丢掉原图的 EXIF/GPS，避免把拍摄位置带到服务器；但**方向必须先应用再丢元数据**，
 * 否则竖拍照片上传后是躺倒的（真机反馈：头像/封面横着）。
 */
object ProfileImageProcessor {
    private const val JPEG_QUALITY = 88

    /** @return 压缩后的 JPEG；解码失败返回 null。 */
    fun compress(raw: ByteArray, avatar: Boolean): ByteArray? {
        if (raw.isEmpty()) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val targetW = if (avatar) ProfileImageSpec.AVATAR_SIZE else ProfileImageSpec.BACKGROUND_WIDTH
            val targetH = if (avatar) ProfileImageSpec.AVATAR_SIZE else ProfileImageSpec.BACKGROUND_HEIGHT
            val maxDimension = maxOf(targetW, targetH)
            val sample = ProfileImageSpec.inSampleSize(bounds.outWidth, bounds.outHeight, maxDimension)
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = BitmapFactory.decodeByteArray(raw, 0, raw.size, options) ?: return null
            // 解码后立刻应用 EXIF 方向（重编码会清掉元数据，错过这一步就再也没有方向信息了）。
            // 读不到方向 / 已是正向时返回原对象，不需要多占一块内存。
            val oriented = ExifOrientation.applyTo(decoded, readOrientation(raw))
            if (oriented !== decoded) decoded.recycle()
            try {
                val crop = ProfileImageSpec.centerCropRect(oriented.width, oriented.height, targetW, targetH)
                val cropped = Bitmap.createBitmap(oriented, crop[0], crop[1], crop[2], crop[3])
                try {
                    val scaled = Bitmap.createScaledBitmap(cropped, targetW, targetH, true)
                    try {
                        val out = ByteArrayOutputStream()
                        scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                        out.toByteArray()
                    } finally {
                        if (scaled !== cropped) scaled.recycle()
                    }
                } finally {
                    if (cropped !== oriented) cropped.recycle()
                }
            } finally {
                oriented.recycle()
            }
        }.getOrNull()
    }

    /** 读 EXIF 方向；任何异常（非 JPEG/流不支持/无标签）都按"正向"处理。 */
    private fun readOrientation(raw: ByteArray): Int = runCatching {
        ByteArrayInputStream(raw).use { stream ->
            ExifInterface(stream).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
}

/**
 * EXIF Orientation（1..8）→ 旋转/镜像变换。纯逻辑（不依赖 Android Graphics），可单测。
 *
 * 取值含义（Exif 规范）：
 * 1 正向；2 水平镜像；3 旋转 180°；4 垂直镜像；5 主对角镜像（转置）；
 * 6 顺时针 90°（手机竖拍最常见）；7 副对角镜像；8 顺时针 270°。
 */
object ExifOrientation {
    data class Transform(
        val rotationDegrees: Int,
        val flipHorizontal: Boolean = false,
        val flipVertical: Boolean = false,
    ) {
        val isIdentity: Boolean
            get() = rotationDegrees == 0 && !flipHorizontal && !flipVertical
    }

    fun transform(orientation: Int): Transform = when (orientation) {
        2 -> Transform(0, flipHorizontal = true)
        3 -> Transform(180)
        4 -> Transform(0, flipVertical = true)
        5 -> Transform(90, flipHorizontal = true) // 转置：先转 90° 再水平镜像
        6 -> Transform(90)
        7 -> Transform(270, flipHorizontal = true) // 副对角：先转 270° 再水平镜像
        8 -> Transform(270)
        else -> Transform(0) // 1 / ORIENTATION_UNDEFINED / 读不出方向
    }

    /**
     * 按 EXIF 方向旋转/镜像。
     *
     * @return 变换后的新 Bitmap；不需要变换或系统调用失败时返回**原对象**。
     *         调用方负责：`if (oriented !== source) source.recycle()`，最后回收 oriented。
     */
    fun applyTo(bitmap: Bitmap, orientation: Int): Bitmap {
        val t = transform(orientation)
        if (t.isIdentity) return bitmap
        val matrix = Matrix()
        if (t.rotationDegrees != 0) matrix.postRotate(t.rotationDegrees.toFloat())
        if (t.flipHorizontal) matrix.postScale(-1f, 1f)
        if (t.flipVertical) matrix.postScale(1f, -1f)
        // createBitmap 会自动把镜像后的负坐标平移回画面内
        return runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrDefault(bitmap)
    }
}
