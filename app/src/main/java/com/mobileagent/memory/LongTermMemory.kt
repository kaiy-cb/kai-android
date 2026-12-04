package com.mobileagent.memory

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 长期记忆文件（MEMORY.md）的读写。
 *
 * 位置：`files/memory/MEMORY.md`（App 私有目录，用户可在设置页查看/编辑；
 * 文件工具也能读写同一路径，所以用户让别的 AI 帮忙改也可以）。
 *
 * 隐私：**只在"记忆"开关打开时注入与写入**（开关默认关）；关着时不读不写。
 * 不存密码/Key——工具描述和提示词都写明。
 */
object LongTermMemory {

    private const val DIR = "memory"
    private const val FILE = "MEMORY.md"

    fun dir(context: Context): File =
        File(context.filesDir, DIR).also { runCatching { it.mkdirs() } }

    fun file(context: Context): File = File(dir(context), FILE)

    fun read(context: Context): String = runCatching {
        val f = file(context)
        if (f.isFile) f.readText().take(MemoryFormat.MAX_ENTRY_CHARS * 50) else ""
    }.getOrDefault("")

    /** 注入系统提示词的内容（已按预算裁剪）；没有内容返回 null。 */
    fun injectable(context: Context, maxChars: Int = 6_000): String? =
        MemoryFormat.renderForPrompt(read(context), maxChars)

    fun append(context: Context, entry: String, now: Long = System.currentTimeMillis()): String? {
        val clean = entry.trim()
        if (clean.isEmpty()) return null
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now))
        val next = MemoryFormat.appendEntry(read(context), clean, date)
        return if (write(context, next)) clean else null
    }

    fun write(context: Context, content: String): Boolean = runCatching {
        val f = file(context)
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, FILE + ".tmp")
        tmp.writeText(content)
        // 2026-10-31 审计：旧实现先 delete 再 rename，中间崩溃会把长期记忆直接弄丢。
        // POSIX rename() 本身可原子替换已有文件，先尝试直接 rename；失败才降级删+改名。
        if (tmp.renameTo(f)) return@runCatching true
        if (f.exists()) f.delete()
        tmp.renameTo(f)
    }.getOrDefault(false)

    fun clear(context: Context): Boolean = runCatching { file(context).delete() }.getOrDefault(false)

    /** 路径（给模型/提示词用）。 */
    fun pathForModel(context: Context): String = file(context).absolutePath
}
