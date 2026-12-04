package com.mobileagent.agent

import com.mobileagent.data.db.MessageRow
import java.io.File

/**
 * 「✨ 优化提示词」的上下文摘要（2026-11-03 第六轮，用户明确要求参考上下文）。
 *
 * 原则（避免成本和隐私失控）：
 * - **不发送整个项目**，只在本机生成一段有上限的摘要（默认 ≤3000 字符）；
 * - 最近对话只取最后 6 条用户/助手消息，每条截断；
 * - 项目摘要只读根目录列表 + 几个关键文件的开头（build 配置 / package.json / README / AGENTS），
 *   不读源码正文，不上传文件内容；
 * - 纯函数部分可单测；文件读取放在 [summarizeWorkspace]，由调用方切到 IO 线程。
 */
object PromptContextBuilder {

    const val MAX_CONTEXT_CHARS = 3000
    private const val MAX_RECENT_MESSAGES = 6
    private const val MAX_MESSAGE_CHARS = 500
    private const val MAX_PROJECT_CHARS = 1200
    private const val MAX_FILE_EXCERPT = 350
    private const val MAX_FILE_BYTES = 200_000L

    /** 最近会话里真正有内容的用户/助手消息（不取工具行、不取思考链）。 */
    fun recentMessages(messages: List<MessageRow>): List<MessageRow> =
        messages.filter { it.role == "user" || it.role == "assistant" }
            .filter { it.content.isNotBlank() }
            .takeLast(MAX_RECENT_MESSAGES)

    /**
     * 组装上下文；没有可用信息（新会话、无工作区、无历史）返回 null，此时优化器退回“只看当前输入”。
     */
    fun build(
        title: String?,
        workspace: String?,
        messages: List<MessageRow>,
        fileSummary: String? = null,
    ): String? {
        val parts = ArrayList<String>(4)
        if (!title.isNullOrBlank()) {
            parts += "会话：" + title.trim().take(120)
        }
        if (!workspace.isNullOrBlank()) {
            parts += "工作区：" + workspace.trim().take(300)
        }
        val recent = recentMessages(messages)
        if (recent.isNotEmpty()) {
            val sb = StringBuilder("最近对话：\n")
            recent.forEach { message ->
                val who = if (message.role == "user") "用户" else "助手"
                sb.append(who).append("：")
                    .append(message.content.trim().replace(Regex("\\s+"), " ").take(MAX_MESSAGE_CHARS))
                    .append('\n')
            }
            parts += sb.toString().trimEnd()
        }
        fileSummary?.takeIf { it.isNotBlank() }?.let {
            parts += "项目摘要：\n" + it.trim()
        }
        if (parts.isEmpty()) return null
        return parts.joinToString("\n\n").take(MAX_CONTEXT_CHARS)
    }

    /**
     * 本机生成项目摘要（IO）：根目录文件列表 + 关键文件开头。
     * 不是代码索引，只给优化器判断“这是什么项目/现在做到哪”。
     */
    fun summarizeWorkspace(root: File): String? {
        if (!root.isDirectory) return null
        val sb = StringBuilder()
        val rootNames = root.listFiles()
            ?.sortedBy { it.name.lowercase() }
            ?.take(24)
            ?.joinToString(", ") { if (it.isDirectory) it.name + "/" else it.name }
            .orEmpty()
        if (rootNames.isNotBlank()) {
            sb.append("根目录：").append(rootNames).append('\n')
        }
        val candidates = listOf(
            "settings.gradle.kts", "settings.gradle",
            "build.gradle.kts", "build.gradle",
            "package.json", "README.md", "AGENTS.md",
        )
        var budget = MAX_PROJECT_CHARS - sb.length
        for (name in candidates) {
            if (budget <= 0) break
            val file = File(root, name)
            if (!file.isFile || file.length() > MAX_FILE_BYTES) continue
            val text = runCatching { file.readText() }.getOrNull() ?: continue
            val excerpt = text.trim().take(MAX_FILE_EXCERPT.coerceAtMost(budget - 40))
            if (excerpt.isBlank()) continue
            val chunk = "文件 $name：\n$excerpt\n"
            sb.append(chunk)
            budget -= chunk.length
        }
        return sb.toString().take(MAX_PROJECT_CHARS).trim().ifBlank { null }
    }
}
