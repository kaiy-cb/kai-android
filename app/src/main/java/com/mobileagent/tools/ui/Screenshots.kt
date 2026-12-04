package com.mobileagent.tools.ui

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 截图的落盘位置。
 *
 * 放 App 自己的外部文件目录（/sdcard/Android/data/<包名>/files/shots）而不是相册：
 * - 不需要任何存储权限，随时能写；
 * - 不会被系统相册扫描打扰用户；
 * - 用户在聊天里点开就能看（FileProvider 已覆盖这个目录）。
 */
object Screenshots {

    fun dir(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "shots").also { runCatching { it.mkdirs() } }

    /** 文件名（纯函数，可单测）：带毫秒时间戳，连拍多张不会互相覆盖。 */
    fun nameFor(at: Long): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date(at))
        return "kai-$stamp.png"
    }

    fun nextFile(context: Context, at: Long = System.currentTimeMillis()): File =
        File(dir(context), nameFor(at))
}
