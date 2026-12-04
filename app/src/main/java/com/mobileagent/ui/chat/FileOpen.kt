package com.mobileagent.ui.chat

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 文件「快速打开」：让回复/工具卡里出现的文件都能一键选第三方应用打开。
 *
 * 为什么需要它（真机反馈两连）：
 * - 回复里只有路径、**工具卡（read_file / list_dir / 解包 dump）里的文件压根没有入口**，
 *   用户还得自己开文件管理器翻——"dump 好的文件不该在下面直接给打开吗"；
 * - 路径在 `/data/…`（root 才能读）时，FileProvider 直接分享会失败。这里做兜底：
 *   **root 通道把文件拷进 App 可分享的缓存目录，再用系统"打开方式"选择器分享**。
 *
 * 安全边界：只在用户**主动点「打开」**时才会拷贝；单文件 >256MB 拒绝（避免塞爆缓存）。
 */
object FileOpen {

    private const val COPY_TIMEOUT_MS = 20_000L
    private const val MAX_COPY_BYTES = 256L * 1024 * 1024

    /**
     * 从一张工具卡里收集可打开的文件：
     * ① 文件类工具（read_file / write_file / edit_file）参数里的 path（绝对路径，最准）；
     * ② 工具输出里出现的路径（list_dir / search_files / run_shell 的结果列表等）。
     */
    fun fromToolCard(name: String, args: String, output: String?): List<String> {
        val paths = LinkedHashSet<String>()
        runCatching {
            Json.parseToJsonElement(args).jsonObject["path"]
                ?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                ?.let { paths.add(it) }
        }
        if (!output.isNullOrBlank()) paths.addAll(FileLinks.extract(output))
        return paths.take(8).toList()
    }

    /** 打开：先直接分享；失败（如 /data 下 root 路径）走 root 拷进缓存再分享。 */
    suspend fun open(context: Context, path: String): Boolean = withContext(Dispatchers.IO) {
        if (File(path).exists() && FileLinks.open(context, path)) return@withContext true
        val copied = copyViaRoot(context, path) ?: return@withContext false
        FileLinks.open(context, copied.absolutePath)
    }

    private fun copyViaRoot(context: Context, path: String): File? = runCatching {
        val known = File(path).length()
        if (known > MAX_COPY_BYTES) return null
        val dir = File(context.cacheDir, "kai_share").apply { mkdirs() }
        val dest = File(dir, path.substringAfterLast('/').ifBlank { "file.bin" })
        val cmd = "cp -f " + quote(path) + " " + quote(dest.absolutePath)
        val process = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        process.inputStream.bufferedReader().readText()
        val finished = process.waitFor(COPY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            return null
        }
        if (process.exitValue() == 0 && dest.exists() && dest.length() > 0) dest else null
    }.getOrNull()

    /** shell 单引号引用（路径可能带空格/中文）。 */
    private fun quote(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}
