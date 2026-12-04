package com.mobileagent.debug

import android.content.Context
import com.mobileagent.BuildConfig
import com.mobileagent.agent.SystemPrompt
import java.io.File

/**
 * 调试用提示词覆盖（仅 debug 构建生效）：把本地文件内容当作「云端完整提示词」使用。
 *
 * 用途：A/B 评测不同版本的云端提示词，不需要把测试版本发布到服务器。
 * 安全边界：
 * - BuildConfig.DEBUG=false 时 read/write 一律返回 null/false，release 行为零变化；
 * - 覆盖内容仍走 SystemPrompt.isUsableCloudRules 同一套校验（2026-10-31 起只拦空串/异常超长；
 *   不合格的文件不会被采用；
 * - 文件放在 App 私有目录，不影响真实云端缓存。
 */
object PromptTestOverride {

    private const val FILE_NAME = "debug_prompt_override.md"

    fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    /** 当前生效的覆盖提示词；无/不合格返回 null。 */
    fun read(context: Context): String? {
        if (!BuildConfig.DEBUG) return null
        val f = file(context)
        if (!f.isFile) return null
        val text = runCatching { f.readText() }.getOrNull()?.trim().orEmpty()
        return text.takeIf { SystemPrompt.isUsableCloudRules(it) }
    }

    /** 写入覆盖提示词；内容不合格返回 false（不会产生半生效状态）。 */
    fun write(context: Context, text: String): Boolean {
        if (!BuildConfig.DEBUG) return false
        val trimmed = text.trim()
        if (!SystemPrompt.isUsableCloudRules(trimmed)) return false
        return runCatching { file(context).writeText(trimmed) }.isSuccess
    }

    fun clear(context: Context): Boolean =
        runCatching { file(context).takeIf { it.exists() }?.delete() ?: true }.getOrDefault(false)
}
