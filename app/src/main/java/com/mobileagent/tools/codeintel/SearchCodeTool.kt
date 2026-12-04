package com.mobileagent.tools.codeintel

import android.content.Context
import com.mobileagent.data.repo.KaiHome
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.WorkspaceHolder
import com.mobileagent.tools.bool
import com.mobileagent.tools.int
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/**
 * `search_code`：在代码库里按内容找东西（literal 或正则），输出 `路径:行号: 行文本`。
 *
 * 为什么不复用 `search_files` 的 grep：设备上 grep 版本/参数差异大，且 `-r` 会扫进
 * build/node_modules/.git，动辄几十秒还把二进制当文本吐出来。这里用纯 Kotlin 递归扫描：
 * 忽略目录、跳过二进制与 >1MB 文件、按结果条数和输出字符数双重截断。
 *
 * 逻辑全部在 [CodeIntel.search] / [CodeIntel.renderSearch]，本类只做参数解析与错误话术。
 */
class SearchCodeTool(private val context: Context) : AgentTool {

    override val name = "search_code"

    override val description =
        "在源码里按文本或正则搜索。"

    override val parameters = schemaObject(
        properties = mapOf(
            "query" to prop("string"),
            "path" to prop("string"),
            "glob" to prop("string"),
            "regex" to prop("boolean"),
            "max_results" to prop("integer"),
            "context_lines" to prop("integer"),
        ),
        required = listOf("query"),
    )

    override val risk = ToolRisk.LOW

    // 2026-11-10：以前没有声明超时，大仓库/正则病态输入时一步能卡十几分钟
    // （群反馈的 1160s 虽是显示假象，但 search_code 本身确实无上限）。
    override val timeoutMs: Long = 60_000

    override suspend fun execute(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val query = args.str("query")?.trim().orEmpty()
        if (query.isEmpty()) {
            return@withContext ToolResult.error("query 不能为空：请给出要搜索的字符串或正则表达式。")
        }

        val basePath = WorkspaceHolder.workspace
            ?: runCatching { KaiHome.base(context).absolutePath }.getOrNull()
        if (basePath.isNullOrBlank()) {
            return@withContext ToolResult.error("请先设置工作区（Workspace）再搜索代码 —— 否则不知道该搜哪个目录。")
        }
        val root = File(basePath)
        if (!root.isDirectory) {
            return@withContext ToolResult.error("工作区不是可读目录：$basePath（请先设置一个存在的目录作为工作区）")
        }

        val sub = args.str("path")?.trim()
        val target = when {
            sub.isNullOrEmpty() || sub == "." || sub == "./" -> root
            else -> File(sub).let { file -> if (file.isAbsolute) file else File(root, sub) }
        }
        if (!target.isDirectory) {
            return@withContext ToolResult.error(
                "目录不存在：${target.absolutePath}（path 应为相对工作区根 $basePath 的子目录，或绝对路径）",
            )
        }

        val maxResults = (args.int("max_results") ?: 40).coerceIn(1, 200)
        val contextLines = (args.int("context_lines") ?: 1).coerceIn(0, 3)
        val regex = args.bool("regex") == true
        val glob = args.str("glob")?.trim()?.takeIf { it.isNotEmpty() }

        val result = CodeIntel.search(
            root = target,
            query = query,
            glob = glob,
            regex = regex,
            maxResults = maxResults,
            contextLines = contextLines,
        )
        result.error?.let { return@withContext ToolResult.error(it) }

        if (result.hits.isEmpty()) {
            val scope = if (glob != null) "（glob=$glob）" else ""
            return@withContext ToolResult.ok(
                "没找到「$query」$scope：已扫描 ${result.scannedFiles} 个文件，0 命中。\n" +
                    "建议：换个关键词/大小写、去掉 glob 限制、确认 path 是否正确；" +
                    "也可以先用 repo_map 看项目结构再搜，更省步数。",
            )
        }

        ToolResult.ok(CodeIntel.renderSearch(result, CodeIntel.DEFAULT_SEARCH_BUDGET))
    }
}
