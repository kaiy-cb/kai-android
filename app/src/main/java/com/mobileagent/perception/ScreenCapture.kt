package com.mobileagent.perception

import android.graphics.Bitmap
import android.util.Base64
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min

/** 截图 → 缩放 → JPEG → Base64（用于后续视觉兜底与调试）。 */
object ScreenCapture {

    data class Encoded(val base64: String, val byteSize: Int, val width: Int, val height: Int)

    fun toJpegBase64(bitmap: Bitmap, maxSide: Int = 1280, quality: Int = 80): Encoded {
        val scale = min(1f, maxSide.toFloat() / max(bitmap.width, bitmap.height))
        val out = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).toInt().coerceAtLeast(1),
                (bitmap.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            bitmap
        }
        val bos = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.JPEG, quality, bos)
        val bytes = bos.toByteArray()
        if (out !== bitmap) out.recycle()
        return Encoded(Base64.encodeToString(bytes, Base64.NO_WRAP), bytes.size, out.width, out.height)
    }
}
