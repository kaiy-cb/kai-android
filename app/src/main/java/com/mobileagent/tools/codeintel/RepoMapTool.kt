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
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/**
 * `repo_map`：把当前工作区压成一张紧凑的「仓库地图」给模型看（项目类型 / 关键清单 /
 * 目录树+代码文件数 / 每个源码文件的关键符号 / 入口与测试线索）。
 *
 * 为什么需要它：模型改代码前如果只靠 list_dir/read_file 一步步摸，会浪费大量步数且容易改错文件；
 * 先给一张 6KB 以内的地图，能直接定位包结构、入口和测试目录，再按需 read_file/search_code。
 *
 * 结果按「根路径 + max_files + depth」的 SHA-256 缓存在 `filesDir/repo-cache/<hash>.txt`，
 * TTL 10 分钟；`refresh=true` 强制重扫。返回内容开头会注明来自缓存还是新扫描。
 */
class RepoMapTool(private val context: Context) : AgentTool {

    override val name = "repo_map"

    override val description =
        "扫描代码仓库，输出项目类型与结构地图。"

    override val parameters = schemaObject(
        properties = mapOf(
            "path" to prop("string"),
            "max_files" to prop("integer"),
            "depth" to prop("integer"),
            "refresh" to prop("boolean"),
        ),
    )

    override val risk = ToolRisk.LOW

    override suspend fun execute(args: JsonObject): ToolResult = withContext(Dispatchers.IO) {
        val basePath = WorkspaceHolder.workspace
            ?: runCatching { KaiHome.base(context).absolutePath }.getOrNull()
        if (basePath.isNullOrBlank()) {
            return@withContext ToolResult.error(
                "请先设置工作区（Workspace）再生成 repo map —— 否则不知道该扫描哪个目录。",
            )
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

        val maxFiles = (args.int("max_files") ?: CodeIntel.DEFAULT_MAX_FILES)
            .coerceIn(1, CodeIntel.HARD_MAX_FILES)
        val depth = (args.int("depth") ?: CodeIntel.DEFAULT_DEPTH)
            .coerceIn(1, CodeIntel.HARD_MAX_DEPTH)
        val refresh = args.bool("refresh") == true

        val cacheDir = File(context.filesDir, CACHE_DIR)
        val cacheFile = File(cacheDir, cacheKey(target.absolutePath, maxFiles, depth) + ".txt")
        val now = System.currentTimeMillis()
        var fromCache = false
        var cachedAgeMinutes = 0L
        var body: String? = null

        if (!refresh && cacheFile.isFile) {
            val age = now - cacheFile.lastModified()
            if (age >= 0 && age < CACHE_TTL_MS) {
                body = runCatching { cacheFile.readText() }.getOrNull()?.takeIf { it.isNotBlank() }
                if (body != null) {
                    fromCache = true
                    cachedAgeMinutes = age / 60_000L
                }
            }
        }

        if (body == null) {
            val fresh = runCatching {
                val model = CodeIntel.scan(target, maxFiles, depth)
                // 预算留出前缀/换行的余量，保证最终输出（含缓存提示行）仍 ≤ 6000 字符
                CodeIntel.render(model, CodeIntel.DEFAULT_MAP_BUDGET - CACHE_PREFIX_RESERVE)
            }.getOrElse {
                return@withContext ToolResult.error("生成 repo map 失败：${it.message ?: it.javaClass.simpleName}")
            }
            body = fresh
            runCatching {
                cacheDir.mkdirs()
                // 顺手清掉超过 24h 的旧缓存，避免 repo-cache 只增不减
                val cutoff = now - 24L * 60L * 60L * 1000L
                cacheDir.listFiles()?.forEach { old ->
                    if (old.isFile && old.lastModified() < cutoff) old.delete()
                }
                cacheFile.writeText(fresh)
            }
        }

        val rendered = body
            ?: return@withContext ToolResult.error("生成 repo map 失败：没有可用的扫描结果")
        val prefix = if (fromCache) {
            "[repo_map] 缓存命中（${cachedAgeMinutes} 分钟前生成，refresh=true 可强制刷新）\n"
        } else {
            "[repo_map] 新扫描\n"
        }
        ToolResult.ok(prefix + rendered)
    }

    private fun cacheKey(targetPath: String, maxFiles: Int, depth: Int): String {
        val raw = "$targetPath|$maxFiles|$depth"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val value = b.toInt() and 0xff
            sb.append(HEX[value ushr 4]).append(HEX[value and 0x0f])
        }
        return sb.toString().take(32)
    }

    private companion object {
        const val CACHE_DIR = "repo-cache"

        /** 缓存有效期：10 分钟（文件改动后最多 10 分钟就能重新看到，refresh=true 立即刷新）。 */
        const val CACHE_TTL_MS = 10L * 60L * 1000L

        /** 给缓存提示行预留的字符数（连同换行），保证输出总长仍 ≤ 6000。 */
        const val CACHE_PREFIX_RESERVE = 100

        val HEX = "0123456789abcdef".toCharArray()
    }
}
