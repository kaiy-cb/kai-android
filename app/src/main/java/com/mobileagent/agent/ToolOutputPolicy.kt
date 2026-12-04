package com.mobileagent.agent

/**
 * 工具结果按类型限长（2026-11-08 P0 质量改造：工具结果去噪）。
 *
 * 为什么需要：逆向/开发任务里 `run_shell` / `read_file` / 目录列表经常一次回灌几万字符，
 * 弱模型会被噪音带偏（翻目录、重复取样、定位不到重点），而且这些 token 每步都付。
 * 已有"超总预算→落盘全文+首尾摘要"的兜底；这里再按工具类型加**更小的单条上限**，
 * 让大输出从一开始就只进"头尾"，全文仍在私有目录可 read_file 读回。
 *
 * 纪律：上限只影响回灌给模型的展示，不改变工具真实执行/落盘内容。
 */
object ToolOutputPolicy {

    /** shell/命令输出：头尾各约 2k 字符，够看结果与错误。 */
    const val SHELL_CAP = 6_000

    /** 文件读取：默认 6k 字符（约 1.5k token），继续读用 offset。 */
    const val FILE_CAP = 6_000

    /** 目录/搜索列表：4k 字符，避免一次灌几百行。 */
    const val DIR_CAP = 4_000

    /** 网页/搜索/下载：6k 字符，保留正文开头与少量尾部。 */
    const val WEB_CAP = 6_000

    /** 屏幕/结构 dump：5k 字符（截图本身只回路径/尺寸，不会太大）。 */
    const val SCREEN_CAP = 5_000

    fun capFor(toolName: String): Int = when (toolName) {
        "run_shell" -> SHELL_CAP
        "read_file" -> FILE_CAP
        "list_dir", "search_files" -> DIR_CAP
        "web_search", "web_fetch", "download_file", "http_request" -> WEB_CAP
        "dump_screen", "screenshot", "ui_tree", "browser_snapshot" -> SCREEN_CAP
        else -> Int.MAX_VALUE
    }

    /** 最终允许回灌的字符数：在原有预算切片基础上再按工具类型封顶。 */
    fun allowed(toolName: String, baseAllowed: Int): Int {
        val base = baseAllowed.coerceAtLeast(1)
        return minOf(base, capFor(toolName))
    }
}
