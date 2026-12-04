package com.mobileagent.perception

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File

/**
 * 把**截图文件**转成能发给模型的图片 base64。
 *
 * 为什么要单独一层：
 * - 截图落盘是 PNG（无损、体积大），发给模型要压成 JPEG（1080p 截图 PNG 可能 2MB+，
 *   压完约 100~200KB，token 与带宽都省一个量级）；
 * - 这里**只做转换，不做决策**——"要不要发"由调用方按（模型是否支持视觉 + 用户开关）决定。
 *
 * 返回 null 表示这张图读不出来/不是图（调用方按"没有截图"处理，不要抛错）。
 */
object ScreenshotPayload {

    /**
     * 发给模型的图片上限边长（越大越贵）。
     *
     * 2026-10-29 从 1280 降到 1024：验收主力已改成 `browser_probe` / `browser_assert` /
     * `ui_diff` 这些**确定性指标**，图片只在"美观/视觉层次不可判定"时兜底。
     * 边长降 20% ≈ 像素降 36%，而 1024 对"看布局有没有明显错位"仍然够用。
     * 真需要高清看设计稿时，调用方可显式传更大的 maxSide。
     */
    const val MAX_SIDE = 1024

    /** JPEG 质量：72（80→72 约省 15% 体积，界面文字仍看得清）。 */
    const val QUALITY = 72

    fun encode(file: File, maxSide: Int = MAX_SIDE, quality: Int = QUALITY): String? {
        if (!file.isFile || file.length() <= 0) return null
        val bitmap = runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull() ?: return null
        return encode(bitmap, maxSide, quality)
    }

    /** 位图版（便于复用）。 */
    fun encode(bitmap: Bitmap, maxSide: Int = MAX_SIDE, quality: Int = QUALITY): String? =
        runCatching { ScreenCapture.toJpegBase64(bitmap, maxSide = maxSide, quality = quality).base64 }.getOrNull()
}
