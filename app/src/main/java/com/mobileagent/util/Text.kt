package com.mobileagent.util

import java.util.Locale

/**
 * 首尾截断：保留开头 [headChars] 与结尾 [tailChars]，中间用省略标记替换。
 *
 * 为什么不用"只留开头"：命令输出/报错的关键信息（失败原因、退出码、路径）通常在**尾部**；
 * 压缩转录、工具结果回灌都必须保留尾部，否则模型只看到前半截会误判"成功了"。
 */
fun headTailClip(text: String, headChars: Int, tailChars: Int): String {
    val head = headChars.coerceAtLeast(1)
    val tail = tailChars.coerceAtLeast(0)
    if (text.length <= head + tail) return text
    val omitted = text.length - head - tail
    return buildString {
        append(text, 0, head)
        append("\n……[中间省略 ").append(omitted).append(" 字符]……\n")
        if (tail > 0) append(text, text.length - tail, text.length)
    }
}

/** 工具输出截断：保留头部 60% 与尾部 30%，中间用省略标记替换。 */
fun truncateMiddle(text: String, maxChars: Int = 12000): String {
    if (text.length <= maxChars) return text
    val headLen = (maxChars * 0.6).toInt().coerceAtLeast(1)
    val tailLen = (maxChars * 0.3).toInt().coerceAtLeast(1)
    val omitted = text.length - headLen - tailLen
    return buildString {
        append(text, 0, headLen)
        append("\n……[省略 ").append(omitted).append(" 字符]……\n")
        append(text, text.length - tailLen, text.length)
    }
}

/**
 * 超长工具输出"已落盘"的说明（打给模型看）。
 *
 * 模型看到的是"首尾摘要 + 这个路径"：需要细节时用 read_file/grep 读全文，
 * 而不是重新执行一遍同样的命令（重跑既慢又可能产生副作用）。
 */
fun oversizeNote(fullPath: String, originalChars: Int): String =
    "\n……[输出过长：原文 $originalChars 字符，全文已写入 $fullPath；" +
        "需要细节用 read_file / grep 读取该文件，不要重复执行同一条命令]……\n"

fun formatDuration(ms: Long): String = if (ms < 1000) {
    "${ms}ms"
} else {
    String.format(Locale.US, "%.1fs", ms / 1000.0)
}

fun formatBytes(bytes: Int): String = when {
    bytes < 1024 -> "${bytes}B"
    bytes < 1024 * 1024 -> "${bytes / 1024}KB"
    else -> String.format(Locale.US, "%.1fMB", bytes / 1024.0 / 1024.0)
}
