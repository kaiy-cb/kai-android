package com.mobileagent.plugin

import java.io.InputStream
import java.io.InputStreamReader

/**
 * 数据插件没有人为文件大小上限。
 *
 * 用 Reader 直接累积 UTF-8 文本，避免先复制一份 ByteArray 再转 String 的双倍峰值内存。
 * 真正的上限只有设备可用内存/存储；调用方负责把 OutOfMemoryError 转成可读提示，不能崩 App。
 */
internal object PluginImportIo {
    fun readUtf8(input: InputStream): String =
        InputStreamReader(input, Charsets.UTF_8).use { it.readText() }
}
