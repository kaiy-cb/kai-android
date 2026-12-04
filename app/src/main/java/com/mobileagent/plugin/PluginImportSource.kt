package com.mobileagent.plugin

/**
 * 插件链接导入的地址解析（2026-11-08）。
 *
 * KAI 插件分两类：**数据型 JSON 清单**（本入口导入）与**代码插件**（插件页下方「从链接导入」）。
 * 常见坑：用户把 GitHub **仓库主页**（返回 HTML）粘到数据插件入口，或把 npm 包当成 KAI 插件。
 *
 * 这里做纯函数转换：GitHub 仓库主页/文件页 → raw.githubusercontent.com 候选地址；
 * 并在抓取后识别 HTML，给出可行动的错误文案。
 */
object PluginImportSource {

    private val githubRepo = Regex("^https://github\\.com/([^/]+)/([^/]+)(?:/(.*))?$")
    private val githubBlob = Regex("^https://github\\.com/([^/]+)/([^/]+)/blob/([^/]+)/(.+)$")
    private val rawHost = "https://raw.githubusercontent.com/"

    /** 依次尝试的候选 URL；第一个是用户输入本身（规范化后）。 */
    fun candidates(raw: String): List<String> {
        val url = raw.trim()
        if (!url.startsWith("https://")) return emptyList()
        val blob = githubBlob.matchEntire(url)
        if (blob != null) {
            val (owner, repo, branch, path) = blob.destructured
            return listOf(rawHost + owner + "/" + repo + "/" + branch + "/" + path)
        }
        val repoMatch = githubRepo.matchEntire(url)
        if (repoMatch != null) {
            val rest = repoMatch.groupValues[3]
            // 仓库子页面（issues/tree 等）不猜，明确报错；仓库根/默认页尝试常见清单名。
            if (rest.isNotBlank()) return listOf(url)
            val (owner, repo) = repoMatch.destructured
            return listOf(
                rawHost + owner + "/" + repo + "/HEAD/plugin.json",
                rawHost + owner + "/" + repo + "/HEAD/kai-plugin.json",
            )
        }
        return listOf(url)
    }

    /** 形如 GitHub 仓库主页（而不是 raw JSON 直链）。 */
    fun isGithubRepoPage(raw: String): Boolean {
        val m = githubRepo.matchEntire(raw.trim()) ?: return false
        return m.groupValues[3].isBlank()
    }

    /** 抓回来的内容其实是网页（HTML），不是插件 JSON。 */
    fun isHtml(body: String): Boolean {
        val head = body.trimStart().take(256).lowercase()
        return head.startsWith("<!doctype html") || head.startsWith("<html") || head.contains("<head>")
    }

    /** 给用户的可行动错误（不暴露内部实现）。 */
    fun importHint(raw: String): String {
        val url = raw.trim()
        return when {
            isGithubRepoPage(url) ->
                "这是 GitHub 仓库主页，不是插件 JSON 直链。数据插件请填能直接打开 JSON 的地址" +
                    "（raw.githubusercontent.com/…/plugin.json）；代码插件请用插件页下方「从链接导入」。"
            url.contains("npmjs.com") || url.contains("npm install") ->
                "这是 npm 包/代码插件仓库，不能当数据插件导入；代码插件请用「从链接导入」。"
            else ->
                "链接没有返回插件 JSON。请填写能直接打开 JSON 的地址（raw.githubusercontent.com/…/plugin.json），不要填仓库网页。"
        }
    }
}
