package com.mobileagent.data.remote

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

/**
 * 「从链接 / 仓库一键安装」的纯解析逻辑：不联网、可单测。
 *
 * 支持的输入形态：
 * - `owner/repo`（默认按 GitHub 处理）
 * - `https://github.com/owner/repo`（自动换成归档 zip 地址）
 * - `https://gitee.com/owner/repo`
 * - 任意 http(s) 直链（zip / SKILL.md / mcp.json）
 * - 手机上的本地文件（`/sdcard/Download/xxx.zip` 或 `file://…`）
 */
object RemotePackage {

    private const val MAX_FILE_BYTES = 512 * 1024
    private const val MAX_TOTAL_BYTES = 8 * 1024 * 1024
    private const val MAX_ENTRIES = 500

    private val TEXT_EXT = setOf(
        "md", "markdown", "txt", "json", "yaml", "yml", "toml", "js", "mjs", "ts", "py", "sh",
    )

    /** 用户输入 → 依次尝试的下载地址（GitHub/Gitee 归档都先试 main/master）。 */
    fun candidates(input: String): List<String> {
        val raw = input.trim()
        if (raw.isEmpty()) return emptyList()
        if (raw.startsWith("/") || raw.startsWith("file://")) return listOf(raw)
        if (raw.startsWith("http://") || raw.startsWith("https://")) {
            val repo = repoPathOf(raw) ?: return listOf(raw)
            return archiveUrls(repo.first, repo.second, raw.contains("gitee.com"))
        }
        val m = Regex("^([\\w.-]+)/([\\w.-]+?)(?:\\.git)?$").find(raw) ?: return emptyList()
        return archiveUrls(m.groupValues[1], m.groupValues[2], gitee = false)
    }

    /** 仓库首页链接 → (owner, repo)；不是仓库首页（例如 zip 直链）返回 null。 */
    private fun repoPathOf(url: String): Pair<String, String>? {
        val clean = url.trimEnd('/')
        val m = Regex("^https?://(?:www\\.)?(?:github|gitee)\\.com/([\\w.-]+)/([\\w.-]+?)(?:\\.git)?$").find(clean)
            ?: return null
        return m.groupValues[1] to m.groupValues[2]
    }

    private fun archiveUrls(owner: String, repo: String, gitee: Boolean): List<String> =
        if (gitee) {
            listOf(
                "https://gitee.com/$owner/$repo/repository/archive/master.zip",
                "https://gitee.com/$owner/$repo/repository/archive/main.zip",
            )
        } else {
            listOf(
                "https://codeload.github.com/$owner/$repo/zip/refs/heads/main",
                "https://codeload.github.com/$owner/$repo/zip/refs/heads/master",
            )
        }

    /** 解压 zip：只保留文本文件，并限制单文件/总量/条目数（防止巨型仓库吃爆内存）。 */
    fun unzip(bytes: ByteArray): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var total = 0
        var count = 0
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break

                // ⚠️ 计数必须在**任何 continue 之前**（真 bug，差点成 zip 炸弹）：
                // ZipInputStream.getNextEntry() 内部会先 closeEntry()，而 closeEntry() 的实现是
                // while(read(...) != -1); —— 也就是说**被我们跳过的条目仍会被完整解压**。
                // 原来"扩展名不在白名单就 continue"写在计数之前，于是跳过多少条目都不计数，
                // MAX_ENTRIES 形同虚设：12MB 输入按 deflate 压缩比可放大成约 12GB 解压工作量。
                count++
                if (count > MAX_ENTRIES) break

                if (entry.isDirectory) continue
                val ext = entry.name.substringAfterLast('.', "").lowercase()
                if (ext !in TEXT_EXT) continue
                val buffer = ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                var size = 0
                while (true) {
                    val read = zip.read(chunk)
                    if (read <= 0) break
                    size += read
                    if (size > MAX_FILE_BYTES) break
                    buffer.write(chunk, 0, read)
                }
                if (size > MAX_FILE_BYTES) continue
                val text = buffer.toString("UTF-8")
                total += text.length
                // 总量上限独立判断（原来它和 count 挤在一行，配合上面漏计等于没有）
                if (total > MAX_TOTAL_BYTES) break
                out[entry.name] = text
            }
        }
        return out
    }

    /** 技能正文：优先 SKILL.md，其次任何带 frontmatter 的 .md。 */
    fun skillContents(files: Map<String, String>): List<String> {
        val skillFiles = files.filterKeys {
            it.substringAfterLast('/').equals("SKILL.md", ignoreCase = true)
        }
        if (skillFiles.isNotEmpty()) return skillFiles.values.toList()
        return files.filterKeys { it.substringAfterLast('.').equals("md", ignoreCase = true) }
            .filterValues { hasFrontmatter(it) }
            .values.toList()
    }

    /** MCP 配置：含 mcpServers 的 json。 */
    fun mcpJson(files: Map<String, String>): List<String> =
        files.filterKeys { it.substringAfterLast('.').equals("json", ignoreCase = true) }
            .filterValues { it.contains("\"mcpServers\"") || it.contains("\"mcp_servers\"") }
            .values.toList()

    fun isZip(bytes: ByteArray): Boolean =
        bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()

    private fun hasFrontmatter(text: String): Boolean {
        val head = text.trimStart()
        if (!head.startsWith("---")) return false
        val end = head.indexOf("\n---", startIndex = 3)
        if (end < 0) return false
        return head.substring(3, end).contains("name:")
    }
}
