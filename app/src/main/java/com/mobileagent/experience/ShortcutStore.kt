package com.mobileagent.experience

import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** 一条快捷路径（一个 App 一份文件）的清单项。 */
data class Shortcut(
    /** 文件基础名（去 .md），即 App 名 */
    val app: String,
    /** 绝对路径（注入提示词后模型用 read_file 读它） */
    val path: String,
    /** 一行说明（取文件第一个非空行，去掉 # 前缀） */
    val title: String,
    val sizeBytes: Long,
)

/**
 * 快捷路径（P2-12，Mobile-Agent-E 路线）：某个 App 里**验证过能走通**的固定步骤沉淀成文件，
 * 下次同类任务把清单注入提示词，命中就按它走（执行前先校验它写的前置条件）。
 *
 * 与「记忆」（experience/，用户开关控制）**是两回事**：它是任务经验，和 notes/ 同类——
 * 由 Agent 自己读写，不需要用户开任何开关；同样地，**不该往里写用户隐私**。
 *
 * 存储：`files/shortcuts/<App>.md`，内部格式由提示词约定（## 前置条件 / ## 步骤 / ## 备注）。
 * 这里只做**清单读取与渲染**——详细步骤是给模型读的，代码不解析它的内部结构。
 * 目录由外部给（Hilt 从 filesDir 拼，单测给临时目录），全部边界都能在 JVM 单测里跑。
 */
@Singleton
class ShortcutStore @Inject constructor(
    @ShortcutsDir private val directory: File,
) {

    fun folderPath(): String = directory.absolutePath

    /** 清单：按最近更新排序（刚沉淀的最相关），跳过非 .md 与读不出来的。 */
    fun list(): List<Shortcut> {
        val dir = directory
        if (!dir.isDirectory) return emptyList()
        val files = runCatching { com.mobileagent.util.SafeFiles.listFiles(dir)?.toList() }.getOrNull().orEmpty()
        return files
            .filter { it.isFile && it.name.endsWith(".md", ignoreCase = true) }
            .sortedByDescending { it.lastModified() }
            .take(MAX_FILES)
            .mapNotNull { f ->
                val app = f.name.removeSuffix(".md").removeSuffix(".MD").ifBlank { f.name }
                Shortcut(
                    app = app,
                    path = f.absolutePath,
                    title = titleOf(f) ?: (app + " 的操作步骤"),
                    sizeBytes = f.length(),
                )
            }
    }

    /**
     * 注入提示词的清单文本；没有快捷路径时返回 null（不注入空节，省 token）。
     *
     * 只注入「App + 一行说明 + 路径」，**不注入正文**：正文有多长不可控，
     * 让模型真要用时自己 read_file——省的是每次任务的常驻上下文。
     */
    fun render(): String? {
        val items = list()
        if (items.isEmpty()) return null
        val sb = StringBuilder()
        sb.appendLine("## 快捷路径（在这些 App 上验证过的固定步骤，命中就先照它走）")
        sb.appendLine(
            "任务命中下面某个 App 时：**先 read_file 那份文件，先校验它写的前置条件**" +
                "（在哪个页面 / 登录状态 / 设置项），条件符合就按步骤走（省探索、少翻车）；" +
                "条件不符就**别硬用**，按当前界面正常做，做完把文件更新成新的正确步骤。",
        )
        var used = 0
        items.forEach { s ->
            val line = "- " + s.app + "：" + s.title + "（read_file " + s.path + "）"
            if (used + line.length > MAX_INJECT_CHARS) return@forEach
            sb.appendLine(line)
            used += line.length
        }
        return sb.toString().trimEnd()
    }

    /** 取文件第一行有内容的文本当说明；空文件返回 null。 */
    private fun titleOf(file: File): String? = runCatching {
        file.useLines { lines ->
            lines.map { it.trim() }
                .firstOrNull { it.isNotEmpty() }
                ?.trimStart('#', '*', '-', ' ')
                ?.trim()
                ?.take(TITLE_MAX)
                ?.takeIf { it.isNotEmpty() }
        }
    }.getOrNull()

    companion object {
        /** 注入清单最多列几个 App（多了会挤占每次请求的上下文）。 */
        const val MAX_FILES = 8

        /** 注入清单总字符上限。 */
        const val MAX_INJECT_CHARS = 1_200

        const val TITLE_MAX = 60

        /** 给单测用：直接指定目录，不经过 Android。 */
        fun inDirectory(directory: File): ShortcutStore = ShortcutStore(directory)
    }
}
