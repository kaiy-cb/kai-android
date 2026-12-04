package com.mobileagent.tools.codeintel

import java.io.File
import java.nio.file.Files
import java.util.Locale

/**
 * `repo_map` / `search_code` 的纯逻辑层（无 Android 依赖，可直接在 JVM 单测里用临时目录跑）。
 *
 * 两个用途：
 * 1. [scan] + [render]：生成**紧凑的 repo map**（项目类型 / 关键清单 / 目录树+文件数 / 关键符号 /
 *    入口与测试线索），总字符数由调用方传入的预算卡死，避免把整个仓库灌进模型上下文；
 * 2. [search] + [renderSearch]：纯 Kotlin 文本搜索（literal / regex / glob），不依赖设备上的
 *    rg/grep —— 手机环境里那两者经常不存在或版本怪。搜索同样有文件数、单文件大小、二进制、
 *    命中条数与输出字符数五道闸门。
 *
 * 约定：所有对外路径统一用正斜杠（`/`）表示，跨平台一致，模型拿到就能直接喂给 read_file。
 */
object CodeIntel {

    // ------------------------------------------------------------------ 常量

    /**
     * 扫描/搜索时一律跳过的目录名：构建产物、依赖缓存、IDE 目录。
     * 另外所有以 `.` 开头的目录（.git/.gradle/.idea/.kotlin…）也全部跳过，见 [isIgnoredDir]。
     */
    val IGNORED_DIRS: Set<String> = linkedSetOf(
        ".git", "build", "node_modules", ".gradle", ".kotlin", "dist",
        ".idea", "out", "target", "vendor", "__pycache__", "Pods", ".next", "coverage",
    )

    /** 单个文件读取上限：超过就跳过（大日志/大生成文件读了只会撑爆内存和上下文）。 */
    const val MAX_FILE_BYTES: Long = 1024L * 1024L

    const val DEFAULT_MAX_FILES = 800
    const val HARD_MAX_FILES = 3000
    const val DEFAULT_DEPTH = 5
    const val HARD_MAX_DEPTH = 8

    /** 每个文件最多提取几个符号；全局符号总数上限（约 200，避免 map 被符号撑爆）。 */
    const val MAX_SYMBOLS_PER_FILE = 8
    const val MAX_SYMBOLS_TOTAL = 200

    /** repo map / search_code 默认输出预算（字符数）。 */
    const val DEFAULT_MAP_BUDGET = 6000
    const val DEFAULT_SEARCH_BUDGET = 8000

    /** 一次搜索最多考察多少个候选文件（防止在几万文件的目录里卡死；超了标记「可能截断」）。 */
    // 2026-11-10：5000 个候选文件 × 逐行正则，在最坏情况下要跑很久（工具已加 60s 超时，
    // 这里再降上限，避免超时后后台线程还长时间占 CPU）。
    const val MAX_SEARCH_FILES = 2000

    private const val MAX_HIT_TEXT = 300
    private const val MAX_CONTEXT_TEXT = 160
    private const val MAX_HINTS = 10
    private const val MAX_MANIFESTS = 12
    private const val MANIFEST_WALK_DEPTH = 3
    private const val MANIFEST_WALK_DIRS = 300

    /** repo_map 认为是「文本/代码」的扩展名（图片、so、dex、apk 等一律不算）。 */
    private val CODE_EXTENSIONS: Set<String> = linkedSetOf(
        "kt", "kts", "java", "xml", "gradle", "properties", "toml", "yml", "yaml",
        "json", "md", "txt", "js", "mjs", "cjs", "ts", "tsx", "jsx", "py", "go", "rs",
        "c", "h", "cc", "cpp", "cxx", "hpp", "cs", "swift", "m", "mm", "dart",
        "html", "htm", "css", "scss", "sass", "less", "vue", "svelte",
        "sh", "bash", "bat", "cmd", "ps1", "sql", "proto", "lua", "rb", "php", "pl",
        "r", "cmake", "mk", "ino", "ini", "cfg", "conf", "env", "gitignore",
    )

    /** 没有扩展名但确实是文本/脚本的常见文件名（小写）。 */
    private val CODE_FILE_NAMES: Set<String> = linkedSetOf(
        "makefile", "dockerfile", "readme", "license", "procfile", "gemfile", "rakefile",
    )

    /** 关键清单文件名（小写）：项目类型识别 + repo map 的「清单文件」一节用。 */
    private val MANIFEST_NAMES: Set<String> = linkedSetOf(
        "settings.gradle.kts", "settings.gradle", "build.gradle.kts", "build.gradle",
        "gradle.properties", "libs.versions.toml", "androidmanifest.xml",
        "package.json", "package-lock.json", "pnpm-lock.yaml", "yarn.lock",
        "pubspec.yaml", "requirements.txt", "pyproject.toml", "setup.py", "pipfile",
        "cargo.toml", "go.mod", "pom.xml",
        "index.html", "vite.config.ts", "next.config.js",
        "docker-compose.yml", "dockerfile",
    )

    /** 入口文件的常见名字（小写）—— 出现在 repo map 的「入口线索」里。 */
    private val ENTRY_FILE_NAMES: Set<String> = linkedSetOf(
        "mainactivity.kt", "main.kt", "main.java", "main.py", "app.py", "main.dart",
        "index.js", "index.ts", "main.js", "main.ts", "index.html",
        "main.go", "main.rs", "lib.rs", "app.tsx", "app.jsx", "main.tsx",
    )

    /** 测试相关目录名（小写）—— 用于「测试目录线索」。 */
    private val TEST_DIR_NAMES: Set<String> = linkedSetOf(
        "test", "tests", "androidtest", "unittest", "unittests", "__tests__", "spec", "specs",
    )

    /**
     * 常见源码目录名（小写）。遍历时**先钻这些目录**：真实仓库根目录常混着备份/产物/文档目录
     * （比如 `_backups/`），按字母序走会在 max_files 用尽前一个源码文件都没扫到。
     * 文件排在源码目录之后、其它目录之前：根目录清单已经由 [findManifests] 单独找到，不怕后扫。
     */
    private val SOURCE_DIR_NAMES: Set<String> = linkedSetOf(
        "app", "src", "lib", "libs", "android", "modules", "packages", "server", "backend",
        "core", "feature", "features", "shared", "common", "ui", "data", "domain", "main",
    )

    /** repo map 渲染时目录/符号的最大行数（先保这两个有用的部分，不让目录树吃光预算）。 */
    private const val MAX_RENDER_DIRS = 80
    private const val MAX_RENDER_SYMBOL_FILES = 120

    // ------------------------------------------------------------------ 数据模型

    /** 一个目录在 repo map 里的一行：相对路径 + 该目录（含子目录）里的代码文件数（根目录路径为空串）。 */
    data class DirInfo(val path: String, val files: Int)

    /** 一个文件提取到的关键符号（已格式化，如 `class RepoMapTool` / `fun scan`）。 */
    data class FileSymbols(val path: String, val symbols: List<String>)

    /** [scan] 的结果。[render] 把它压成 ≤ budgetChars 的文本。 */
    data class RepoMapModel(
        val rootPath: String,
        val projectType: String,
        val manifests: List<String>,
        val directories: List<DirInfo>,
        val symbols: List<FileSymbols>,
        val hints: List<String>,
        val scannedFiles: Int,
        val maxFiles: Int,
        val depth: Int,
        val truncated: Boolean,
    )

    /** 搜索命中行的一行上下文。 */
    data class ContextLine(val line: Int, val text: String)

    /** 一条搜索命中：相对路径 + 1-based 行号 + 命中行文本（已压缩长度）。 */
    data class SearchHit(
        val path: String,
        val line: Int,
        val text: String,
        val context: List<ContextLine> = emptyList(),
    )

    /** [search] 的结果；[error] 非空表示参数/正则不合法，此时 [hits] 为空。 */
    data class SearchResult(
        val rootPath: String,
        val query: String,
        val regex: Boolean,
        val glob: String?,
        val hits: List<SearchHit>,
        val scannedFiles: Int,
        val truncated: Boolean,
        val error: String? = null,
    )

    // ------------------------------------------------------------------ repo map：扫描

    /**
     * 扫描 [root]，产出 repo map 的模型。
     *
     * 文件扫描不限深度（只是目录树渲染限 [depth]）：Android 工程的源码在
     * `app/src/main/java/com/<pkg>/...` 往往超过 5 层，限深会把源码全漏掉；深层文件只把
     * 计数累加到 depth 以内的祖先目录上。
     *
     * @param maxFiles 最多收录多少个代码文件（超过即标记 truncated，不再往下扫）
     * @param depth    目录树最大深度（根 = 0）
     */
    fun scan(
        root: File,
        maxFiles: Int = DEFAULT_MAX_FILES,
        depth: Int = DEFAULT_DEPTH,
    ): RepoMapModel {
        val max = maxFiles.coerceIn(1, HARD_MAX_FILES)
        val maxDepth = depth.coerceIn(1, HARD_MAX_DEPTH)
        val manifests = findManifests(root)
        val projectType = projectTypeOf(manifests)

        val dirCounts = LinkedHashMap<String, Int>()
        val symbols = ArrayList<FileSymbols>()
        val hints = LinkedHashSet<String>()
        var scanned = 0
        var symbolTotal = 0
        var truncated = false

        fun walk(dir: File, dirDepth: Int, ancestors: List<String>) {
            if (truncated) return
            val entries = orderedEntries(dir)
            val relDir = relativePath(root, dir)
            // 目录树只记 depth 以内的目录（渲染层限深）；更深的文件照样扫，但只把计数累加到
            // depth 以内可见的祖先上 —— 否则 Android 工程 app/src/main/java/com/xxx/... 默认
            // depth=5 时一个源码文件都扫不到（真机验收发现的问题）。
            val visible = if (dirDepth <= maxDepth) {
                dirCounts.getOrPut(relDir) { 0 }
                ancestors + relDir
            } else {
                ancestors
            }
            if (relDir.isNotEmpty() && isTestDir(relDir)) hints.add("测试目录 $relDir/")

            for (entry in entries) {
                if (truncated) return
                if (entry.isDirectory) {
                    if (!isIgnoredDir(entry.name) && !isSymlink(entry)) {
                        walk(entry, dirDepth + 1, visible)
                    }
                    continue
                }
                if (!entry.isFile) continue
                if (entry.length() > MAX_FILE_BYTES || !isCodeFile(entry)) continue
                if (scanned >= max) {
                    truncated = true
                    return
                }
                scanned++
                // 每个可见祖先的计数 = 它（含更深子目录）里的代码文件数
                for (ancestor in visible) {
                    dirCounts[ancestor] = (dirCounts[ancestor] ?: 0) + 1
                }
                val rel = relativePath(root, entry)
                if (isEntryFileName(entry.name)) hints.add("入口文件 $rel")
                if (symbolTotal < MAX_SYMBOLS_TOTAL) {
                    val found = extractSymbols(entry)
                    if (found.isNotEmpty()) {
                        symbols.add(FileSymbols(rel, found))
                        symbolTotal += found.size
                    }
                }
            }
        }
        walk(root, 0, emptyList())

        return RepoMapModel(
            rootPath = root.absolutePath,
            projectType = projectType,
            manifests = manifests,
            directories = dirCounts.map { (path, count) -> DirInfo(path, count) },
            symbols = symbols,
            hints = hints.take(MAX_HINTS),
            scannedFiles = scanned,
            maxFiles = max,
            depth = maxDepth,
            truncated = truncated,
        )
    }

    /**
     * 把 [RepoMapModel] 渲染成 ≤ [budgetChars] 的紧凑文本。
     *
     * 结构：标题/根/项目类型/清单/规模 → 目录树（每目录代码文件数）→ 关键符号 → 入口/测试线索。
     * 超预算时按整行截断并追加「已截断」提示，**绝不**返回超过预算的字符串。
     */
    fun render(model: RepoMapModel, budgetChars: Int = DEFAULT_MAP_BUDGET): String {
        val limit = budgetChars.coerceAtLeast(400)
        val marker = "…（已截断。用 path 指定子目录，或降低 max_files/depth）"
        val sb = StringBuilder()
        var cut = false

        fun add(line: String = "") {
            if (cut) return
            if (sb.length + line.length + 1 > limit - marker.length - 2) {
                cut = true
                return
            }
            sb.append(line).append('\n')
        }

        add("# Repo Map")
        add("根：${model.rootPath}")
        add("项目类型：${model.projectType}")
        add("清单：" + model.manifests.take(MAX_MANIFESTS).joinToString(", ").ifEmpty { "（未发现关键清单）" })
        add(
            "规模：" + model.scannedFiles + " 个代码文件" +
                (if (model.truncated) "（已达 max_files=${model.maxFiles} 上限，可能还有更多）" else "") +
                "；目录深度 ≤ ${model.depth}",
        )

        add("")
        add("## 目录树（括号内为该目录及其子目录的代码文件数）")
        val sortedDirs = model.directories.sortedBy { it.path }
        if (sortedDirs.isEmpty()) add(". (0)")
        for (d in sortedDirs.take(MAX_RENDER_DIRS)) {
            val label = if (d.path.isEmpty()) "." else d.path + "/"
            val indent = if (d.path.isEmpty()) "" else "  ".repeat(d.path.count { it == '/' } + 1)
            add("$indent$label (${d.files})")
        }
        if (sortedDirs.size > MAX_RENDER_DIRS) {
            add("…（另有 ${sortedDirs.size - MAX_RENDER_DIRS} 个目录未列出，用 path 收窄范围）")
        }

        if (model.symbols.isNotEmpty()) {
            add("")
            add("## 关键符号（每文件 ≤$MAX_SYMBOLS_PER_FILE 个，全局 ≤$MAX_SYMBOLS_TOTAL 个）")
            for (file in model.symbols.take(MAX_RENDER_SYMBOL_FILES)) {
                add("${file.path}: ${file.symbols.joinToString(", ")}")
            }
            if (model.symbols.size > MAX_RENDER_SYMBOL_FILES) {
                add("…（另有 ${model.symbols.size - MAX_RENDER_SYMBOL_FILES} 个文件的符号未列出）")
            }
        }

        if (model.hints.isNotEmpty()) {
            add("")
            add("## 入口/测试线索")
            for (hint in model.hints) add("- $hint")
        }

        val body = sb.toString().trimEnd()
        if (!cut) return body
        val room = (limit - marker.length - 2).coerceAtLeast(0)
        val head = if (body.length > room) body.take(room).trimEnd() else body
        return head + "\n" + marker
    }

    // ------------------------------------------------------------------ 项目类型 / 清单

    /**
     * 在 [root] 及其浅层子目录里找关键清单文件（限深度 [MANIFEST_WALK_DEPTH]、限目录数，
     * 根目录的清单排在最前面），返回相对路径（`/`）。
     */
    fun findManifests(root: File): List<String> {
        val found = ArrayList<Pair<Int, String>>()
        var dirsVisited = 0

        fun visit(dir: File, depth: Int) {
            if (dirsVisited >= MANIFEST_WALK_DIRS) return
            if (found.size >= MAX_MANIFESTS * 3) return
            dirsVisited++
            val entries = orderedEntries(dir)
            if (entries.isEmpty()) return
            for (entry in entries) {
                if (entry.isFile && entry.name.lowercase(Locale.US) in MANIFEST_NAMES) {
                    found.add(depth to relativePath(root, entry))
                }
            }
            if (depth >= MANIFEST_WALK_DEPTH) return
            for (entry in entries) {
                if (entry.isDirectory && !isIgnoredDir(entry.name) && !isSymlink(entry)) {
                    visit(entry, depth + 1)
                }
            }
        }
        visit(root, 0)

        return found
            .sortedWith(compareBy({ it.first }, { it.second }))
            .map { it.second }
            .distinct()
            .take(MAX_MANIFESTS)
    }

    /**
     * 按清单文件名判断项目类型：Android Gradle / Flutter / Node / Python / Rust / Go / Web / 通用。
     *
     * 顺序有讲究：Flutter 根目录有 pubspec.yaml、android/ 下又有 gradle 清单，必须先判 Flutter；
     * React Native 根目录是 package.json、android/ 下才是 gradle —— 所以「顶层 gradle 工程」
     * 优先于 Node，而不是任意层级。
     */
    fun projectTypeOf(manifests: Collection<String>): String {
        fun top(name: String) = manifests.any { it == name }
        fun anyName(name: String) = manifests.any { it.substringAfterLast('/') == name }
        return when {
            anyName("pubspec.yaml") -> "Flutter"
            top("settings.gradle.kts") || top("settings.gradle") -> "Android Gradle"
            anyName("settings.gradle.kts") || anyName("settings.gradle") -> "Android Gradle"
            anyName("package.json") -> "Node"
            anyName("requirements.txt") || anyName("pyproject.toml") ||
                anyName("setup.py") || anyName("Pipfile") -> "Python"
            anyName("Cargo.toml") -> "Rust"
            anyName("go.mod") -> "Go"
            anyName("index.html") -> "Web"
            anyName("build.gradle.kts") || anyName("build.gradle") ||
                anyName("AndroidManifest.xml") -> "Android Gradle"
            else -> "通用"
        }
    }

    // ------------------------------------------------------------------ 文件过滤 / 符号提取

    /** 目录是否要在扫描/搜索里跳过：显式黑名单，加上一切 `.` 开头的隐藏目录。 */
    fun isIgnoredDir(name: String): Boolean {
        if (name.isEmpty()) return false
        if (name.startsWith(".")) return true
        return name in IGNORED_DIRS
    }

    /** 是否是 repo map 要收录的文本/代码文件（按扩展名/常见文件名白名单）。 */
    fun isCodeFile(file: File): Boolean {
        val name = file.name.lowercase(Locale.US)
        if (name in CODE_FILE_NAMES) return true
        val ext = name.substringAfterLast('.', "")
        return ext.isNotEmpty() && ext in CODE_EXTENSIONS
    }

    /**
     * 从单个文件里提取关键符号（最多 [MAX_SYMBOLS_PER_FILE] 个），已格式化：
     * Kotlin/Java `class|interface|object|fun|enum`；TS/JS `function|class|const X=()=>|export`；
     * Python `class|def`；Go `func|type`；Rust `fn|struct|enum|impl`；Dart `class`。
     *
     * 纯行级启发式（不看语法树）：跳过注释行，命不中就当没有——宁可少报，不要给模型假符号。
     */
    fun extractSymbols(file: File): List<String> {
        val rules = rulesFor(file.extension.lowercase(Locale.US))
        if (rules.isEmpty()) return emptyList()
        val text = runCatching { file.readText() }.getOrNull() ?: return emptyList()
        val found = LinkedHashSet<String>()
        for (rawLine in text.lineSequence()) {
            if (found.size >= MAX_SYMBOLS_PER_FILE) break
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("//") || line.startsWith("*") ||
                line.startsWith("/*") || line.startsWith("#")
            ) {
                continue
            }
            for (rule in rules) {
                val match = rule.regex.find(line) ?: continue
                found.add(rule.format(match))
                if (found.size >= MAX_SYMBOLS_PER_FILE) break
            }
        }
        return found.toList()
    }

    /** 二进制判定：出现 NUL 字节即视为二进制（搜索时整文件跳过，不按行扫）。 */
    fun looksBinary(bytes: ByteArray): Boolean {
        for (b in bytes) {
            if (b == 0.toByte()) return true
        }
        return false
    }

    // ------------------------------------------------------------------ 搜索

    /**
     * 纯 Kotlin 搜索（literal 或 regex），按文件分组、按 [maxResults] 截断。
     *
     * 过滤：忽略目录（[isIgnoredDir]）、> [maxFileBytes] 的文件、二进制文件、最多 [MAX_SEARCH_FILES]
     * 个候选文件。命中行压缩到 300 字符；[contextLines] 为命中行上下各带几行（0..3）。
     */
    fun search(
        root: File,
        query: String,
        glob: String? = null,
        regex: Boolean = false,
        maxResults: Int = 40,
        contextLines: Int = 0,
        maxFileBytes: Long = MAX_FILE_BYTES,
    ): SearchResult {
        val base = SearchResult(
            rootPath = root.absolutePath,
            query = query,
            regex = regex,
            glob = glob,
            hits = emptyList(),
            scannedFiles = 0,
            truncated = false,
        )
        if (!root.isDirectory) return base.copy(error = "路径不存在或不是目录：${root.absolutePath}")
        if (query.isEmpty()) return base.copy(error = "query 不能为空")
        val matcher = if (regex) {
            runCatching { Regex(query) }.getOrElse {
                return base.copy(
                    error = "正则表达式非法：${it.message ?: "无法解析"}（可改用 regex=false 的字面量搜索）",
                )
            }
        } else {
            null
        }
        val limit = maxResults.coerceIn(1, 200)
        val ctx = contextLines.coerceIn(0, 3)
        val globPattern = glob?.trim()?.takeIf { it.isNotEmpty() }

        // 1) 收集候选文件（排序保证输出稳定；忽略目录/大小/glob 在此过滤）
        val candidates = ArrayList<File>()
        var candidateOverflow = false
        val maxCandidates = MAX_SEARCH_FILES
        fun collect(dir: File) {
            if (candidateOverflow) return
            val entries = orderedEntries(dir)
            for (entry in entries) {
                if (candidateOverflow) return
                if (entry.isDirectory) {
                    if (!isIgnoredDir(entry.name) && !isSymlink(entry)) collect(entry)
                    continue
                }
                if (!entry.isFile) continue
                if (entry.length() > maxFileBytes) continue
                val rel = relativePath(root, entry)
                if (globPattern != null && !globMatches(rel, entry.name, globPattern)) continue
                if (candidates.size >= maxCandidates) {
                    candidateOverflow = true
                    return
                }
                candidates.add(entry)
            }
        }
        collect(root)

        // 2) 逐文件扫描；命中数超过上限后立刻停（多找到一条就说明「可能截断」）
        val hits = ArrayList<SearchHit>()
        var scanned = 0
        var moreHits = false
        for (file in candidates) {
            if (moreHits) break
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: continue
            if (looksBinary(bytes)) continue
            scanned++
            val text = String(bytes, Charsets.UTF_8)
            val lines = text.split('\n')
            val rel = relativePath(root, file)
            for (i in lines.indices) {
                val lineText = lines[i].removeSuffix("\r")
                val matched = matcher?.containsMatchIn(lineText) ?: lineText.contains(query)
                if (!matched) continue
                if (hits.size >= limit) {
                    moreHits = true
                    break
                }
                hits.add(
                    SearchHit(
                        path = rel,
                        line = i + 1,
                        text = trimHitText(lineText),
                        context = contextOf(lines, i, ctx),
                    ),
                )
            }
        }

        return base.copy(
            hits = hits,
            scannedFiles = scanned,
            truncated = candidateOverflow || moreHits,
        )
    }

    /**
     * 把搜索结果渲染成 ≤ [budgetChars] 的文本：每条命中一行 `路径:行号: 行文本`（按文件分组，
     * 上下文行缩进在命中行下面），末尾固定统计行，超预算时截断并注明。
     */
    fun renderSearch(result: SearchResult, budgetChars: Int = DEFAULT_SEARCH_BUDGET): String {
        val limit = budgetChars.coerceAtLeast(1000)
        val marker = "…（结果过长已截断：缩小 query/glob 或提高 max_results）"
        val footer = buildString {
            append("扫描 ").append(result.scannedFiles).append(" 文件，命中 ").append(result.hits.size).append(" 条")
            if (result.truncated) append("（可能截断）")
        }
        val header = buildString {
            append("# search_code：").append(result.query.take(80))
            append(if (result.regex) "（正则）" else "（字面量）")
            if (!result.glob.isNullOrBlank()) append("，glob=").append(result.glob)
            append('\n')
            append("根：").append(result.rootPath).append('\n')
        }
        val reserve = footer.length + marker.length + 2
        val sb = StringBuilder(header)
        var cut = false

        outer@ for (hit in result.hits) {
            val main = "${hit.path}:${hit.line}: ${hit.text}"
            if (sb.length + main.length + 1 > limit - reserve) {
                cut = true
                break
            }
            sb.append(main).append('\n')
            for (c in hit.context) {
                val contextLine = "    ${c.line}: ${c.text}"
                if (sb.length + contextLine.length + 1 > limit - reserve) {
                    cut = true
                    break@outer
                }
                sb.append(contextLine).append('\n')
            }
        }
        if (cut) sb.append(marker).append('\n')
        sb.append(footer)
        return sb.toString()
    }

    // ------------------------------------------------------------------ glob

    /**
     * glob 匹配：不含 `/` 的 pattern 按**文件名**匹配（`*.kt`），含 `/` 的按**相对路径**匹配
     * （`src/**/*.py`）。支持 `*`、`?`、`**`，大小写不敏感。
     */
    fun globMatches(relativePath: String, fileName: String, glob: String): Boolean {
        val raw = glob.trim().replace('\\', '/').removePrefix("./")
        if (raw.isEmpty() || raw == "*" || raw == "**") return true
        val target = if (raw.contains('/')) relativePath else fileName
        return globToRegex(raw).matches(target)
    }

    /** 把 glob 转成正则：`**\/` 匹配零或多层目录，`**` 匹配任意字符，`*` 不跨目录，`?` 单字符。 */
    fun globToRegex(glob: String): Regex {
        val pattern = glob.trim().replace('\\', '/').removePrefix("./")
        val sb = StringBuilder("^")
        var i = 0
        while (i < pattern.length) {
            val c = pattern[i]
            when {
                c == '*' && i + 1 < pattern.length && pattern[i + 1] == '*' -> {
                    i += 2
                    if (i < pattern.length && pattern[i] == '/') {
                        sb.append("(?:.*/)?")
                        i++
                    } else {
                        sb.append(".*")
                    }
                    continue
                }
                c == '*' -> sb.append("[^/]*")
                c == '?' -> sb.append("[^/]")
                c == '/' -> sb.append('/')
                c in "\\.^$|()[]{}+" -> sb.append('\\').append(c)
                else -> sb.append(c)
            }
            i++
        }
        sb.append('$')
        return Regex(sb.toString(), RegexOption.IGNORE_CASE)
    }

    // ------------------------------------------------------------------ 内部工具

    private data class SymbolRule(val regex: Regex, val format: (MatchResult) -> String)

    private val KOTLIN_RULES: List<SymbolRule> = listOf(
        SymbolRule(
            Regex("""\b(class|interface|object|enum\s+class)\s+([A-Za-z_][A-Za-z0-9_]*)"""),
        ) { m ->
            val keyword = if (m.groupValues[1].startsWith("enum")) "enum class" else m.groupValues[1]
            "$keyword ${m.groupValues[2]}"
        },
        SymbolRule(
            Regex("""\bfun\s+(?:<[^>]+>\s*)?(?:[A-Za-z_][A-Za-z0-9_.]*\.)?([A-Za-z_][A-Za-z0-9_]*)\s*\("""),
        ) { m -> "fun ${m.groupValues[1]}" },
    )

    private val JAVA_RULES: List<SymbolRule> = listOf(
        SymbolRule(
            Regex("""\b(class|interface|enum|record)\s+([A-Za-z_][A-Za-z0-9_]*)"""),
        ) { m -> "${m.groupValues[1]} ${m.groupValues[2]}" },
    )

    private val JS_RULES: List<SymbolRule> = listOf(
        SymbolRule(
            Regex("""\b(?:export\s+)?(?:default\s+)?(?:async\s+)?function\s*\*?\s*([A-Za-z_$][A-Za-z0-9_$]*)"""),
        ) { m -> "function ${m.groupValues[1]}" },
        SymbolRule(
            Regex("""\b(?:export\s+)?(?:default\s+)?(?:abstract\s+)?class\s+([A-Za-z_$][A-Za-z0-9_$]*)"""),
        ) { m -> "class ${m.groupValues[1]}" },
        SymbolRule(
            Regex(
                """\b(?:export\s+)?(?:const|let|var)\s+([A-Za-z_$][A-Za-z0-9_$]*)\s*=\s*(?:async\s*)?(?:\([^)]*\)|[A-Za-z_$][A-Za-z0-9_$]*)\s*=>""",
            ),
        ) { m -> "const ${m.groupValues[1]} = () =>" },
        SymbolRule(
            Regex("""\bexport\s+(?:default\s+)?(?:const|let|var)\s+([A-Za-z_$][A-Za-z0-9_$]*)"""),
        ) { m -> "export ${m.groupValues[1]}" },
    )

    private val PYTHON_RULES: List<SymbolRule> = listOf(
        SymbolRule(Regex("""^(?:async\s+)?def\s+([A-Za-z_][A-Za-z0-9_]*)""")) { m -> "def ${m.groupValues[1]}" },
        SymbolRule(Regex("""^class\s+([A-Za-z_][A-Za-z0-9_]*)""")) { m -> "class ${m.groupValues[1]}" },
    )

    private val GO_RULES: List<SymbolRule> = listOf(
        SymbolRule(Regex("""^func\s+(?:\([^)]*\)\s*)?([A-Za-z_][A-Za-z0-9_]*)""")) { m ->
            "func ${m.groupValues[1]}"
        },
        SymbolRule(Regex("""^type\s+([A-Za-z_][A-Za-z0-9_]*)(?:\s+(?:struct|interface))?""")) { m ->
            "type ${m.groupValues[1]}"
        },
    )

    private val RUST_RULES: List<SymbolRule> = listOf(
        SymbolRule(
            Regex("""^(?:pub(?:\([^)]*\))?\s+)?(?:async\s+)?(?:unsafe\s+)?fn\s+([A-Za-z_][A-Za-z0-9_]*)"""),
        ) { m -> "fn ${m.groupValues[1]}" },
        SymbolRule(
            Regex("""^(?:pub(?:\([^)]*\))?\s+)?struct\s+([A-Za-z_][A-Za-z0-9_]*)"""),
        ) { m -> "struct ${m.groupValues[1]}" },
        SymbolRule(
            Regex("""^(?:pub(?:\([^)]*\))?\s+)?enum\s+([A-Za-z_][A-Za-z0-9_]*)"""),
        ) { m -> "enum ${m.groupValues[1]}" },
        SymbolRule(
            Regex("""^impl(?:<[^>]*>)?\s+(?:[A-Za-z_][A-Za-z0-9_:<>]*\s+for\s+)?([A-Za-z_][A-Za-z0-9_]*)"""),
        ) { m -> "impl ${m.groupValues[1]}" },
    )

    private val DART_RULES: List<SymbolRule> = listOf(
        SymbolRule(
            Regex("""^(?:(?:abstract|sealed|base|final|interface|mixin)\s+)*class\s+([A-Za-z_][A-Za-z0-9_]*)"""),
        ) { m -> "class ${m.groupValues[1]}" },
    )

    private fun rulesFor(extension: String): List<SymbolRule> = when (extension) {
        "kt", "kts" -> KOTLIN_RULES
        "java" -> JAVA_RULES
        "js", "jsx", "ts", "tsx", "mjs", "cjs", "vue", "svelte" -> JS_RULES
        "py" -> PYTHON_RULES
        "go" -> GO_RULES
        "rs" -> RUST_RULES
        "dart" -> DART_RULES
        else -> emptyList()
    }

    private fun trimHitText(raw: String): String {
        val text = raw.trim()
        return if (text.length <= MAX_HIT_TEXT) text else text.take(MAX_HIT_TEXT) + " …"
    }

    private fun contextOf(lines: List<String>, index: Int, n: Int): List<ContextLine> {
        if (n <= 0) return emptyList()
        val out = ArrayList<ContextLine>(n * 2)
        for (j in (index - n).coerceAtLeast(0) until index) {
            out.add(ContextLine(j + 1, lines[j].removeSuffix("\r").trim().take(MAX_CONTEXT_TEXT)))
        }
        if (index < lines.lastIndex) {
            for (j in index + 1..minOf(index + n, lines.lastIndex)) {
                out.add(ContextLine(j + 1, lines[j].removeSuffix("\r").trim().take(MAX_CONTEXT_TEXT)))
            }
        }
        return out
    }

    /** 相对 [root] 的路径（`/` 分隔）；文件就是根本身时返回空串。 */
    private fun relativePath(root: File, file: File): String {
        val rootPath = root.absolutePath.trimEnd(File.separatorChar)
        val abs = file.absolutePath
        val rel = when {
            abs == rootPath -> ""
            abs.startsWith(rootPath + File.separator) -> abs.substring(rootPath.length + 1)
            else -> abs
        }
        return rel.replace(File.separatorChar, '/')
    }

    private fun isSymlink(file: File): Boolean =
        runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)

    /** 目录内容的确定性顺序：常见源码子目录优先 → 根文件 → 其它子目录（同类按名字排序）。 */
    private fun orderedEntries(dir: File): List<File> {
        val entries = runCatching { dir.listFiles() }.getOrNull() ?: return emptyList()
        return entries.sortedWith(
            compareBy({ entryOrderRank(it) }, { it.name.lowercase(Locale.US) }),
        )
    }

    private fun entryOrderRank(entry: File): Int = when {
        !entry.isDirectory -> 1
        entry.name.lowercase(Locale.US) in SOURCE_DIR_NAMES -> 0
        else -> 2
    }

    private fun isEntryFileName(name: String): Boolean =
        name.lowercase(Locale.US) in ENTRY_FILE_NAMES

    private fun isTestDir(relativeDir: String): Boolean =
        relativeDir.split('/').any { it.lowercase(Locale.US) in TEST_DIR_NAMES }
}
