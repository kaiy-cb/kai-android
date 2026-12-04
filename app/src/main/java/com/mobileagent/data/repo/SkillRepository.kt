package com.mobileagent.data.repo

import android.content.Context
import com.mobileagent.data.db.SkillDao
import com.mobileagent.data.db.SkillEntity
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow

@Singleton
class SkillRepository @Inject constructor(
    private val dao: SkillDao,
    private val store: SkillStore,
    @ApplicationContext private val context: Context,
) {

    companion object {
        /** 一次性迁移标记：老版本技能只存在数据库里，升级后要写成文件夹。 */
        private const val KEY_FOLDER_MIGRATED = "folders_migrated_v2"

        /**
         * 从 SKILL.md 的 frontmatter 里读一个标量字段（**支持 YAML 块标量**）。
         *
         * 2026-10-29 真机内测 bug：`description: |` 这种块标量以前被解析成字面量 "|"，
         * 技能列表里就显示一个竖线（真实案例：内置 `code-degunker` 技能），
         * 注入提示词时描述也是 "|"。这里补上 `|` / `>`（含 `|-` `>-` 变体）与缩进续行。
         *
         * 纯函数、不依赖 YAML 库：只需支持 frontmatter 实际用到的这一小部分。
         */
        internal fun parseYamlField(yaml: String, key: String): String? {
            val lines = yaml.replace("\r\n", "\n").split('\n')
            val keyRe = Regex("^" + Regex.escape(key) + "\\s*:\\s*(.*)$")
            for (i in lines.indices) {
                val m = keyRe.find(lines[i].trimEnd()) ?: continue
                val inline = m.groupValues[1].trim()
                // 块标量：| 保留换行，> 折叠成空格
                if (inline.startsWith("|") || inline.startsWith(">")) {
                    val fold = inline.startsWith(">")
                    val collected = ArrayList<String>()
                    var baseIndent = -1
                    var j = i + 1
                    while (j < lines.size) {
                        val raw = lines[j]
                        if (raw.isBlank()) {
                            collected.add("")
                            j++
                            continue
                        }
                        val indent = raw.takeWhile { it == ' ' || it == '\t' }.length
                        // 回到顶层 key（0 缩进）→ 块结束
                        if (indent == 0) break
                        if (baseIndent < 0) baseIndent = indent
                        if (indent < baseIndent) break
                        collected.add(raw.substring(minOf(indent, raw.length)).trimEnd())
                        j++
                    }
                    while (collected.isNotEmpty() && collected.first().isBlank()) collected.removeAt(0)
                    while (collected.isNotEmpty() && collected.last().isBlank()) {
                        collected.removeAt(collected.size - 1)
                    }
                    return if (fold) {
                        collected.joinToString(" ").replace(Regex("\\s+"), " ").trim()
                    } else {
                        collected.joinToString("\n").trim()
                    }
                }
                // 普通单行值：去一层引号
                var value = inline
                if (value.length >= 2) {
                    val first = value.first()
                    val last = value.last()
                    if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                        value = value.substring(1, value.length - 1)
                    }
                }
                return value.trim()
            }
            return null
        }

        /** 解析单个技能块，返回 (name, description, content)。纯函数，可单测。 */
        fun parseSkillBlock(block: String): Triple<String, String, String>? {
            val text = block.replace("\r\n", "\n").trim()
            if (text.isEmpty()) return null

            var name = ""
            var description = ""
            var body = text

            val frontmatter = Regex("^---\\s*\\n([\\s\\S]*?)\\n---\\s*\\n?", RegexOption.MULTILINE)
                .find(text)
            if (frontmatter != null) {
                val yaml = frontmatter.groupValues[1]
                name = parseYamlField(yaml, "name").orEmpty()
                description = parseYamlField(yaml, "description").orEmpty()
                body = text.substring(frontmatter.range.last + 1).trim()
            }

            if (name.isEmpty()) {
                // 取第一个 markdown 标题
                val heading = Regex("(?m)^#{1,3}\\s+(.+)$").find(body)
                name = heading?.groupValues?.get(1)?.trim().orEmpty()
            }
            if (name.isEmpty()) return null
            if (description.isEmpty()) {
                description = body.lineSequence()
                    .map { it.trim() }
                    .firstOrNull { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("-") }
                    ?.take(60)
                    .orEmpty()
            }
            if (body.isEmpty()) return null
            return Triple(name.take(40), description.take(120), body)
        }

        /** 多个技能用 `===` 行分隔；无分隔符时整体作为一段。纯函数，可单测。 */
        fun splitSkillBlocks(raw: String): List<String> {
            val normalized = raw.replace("\r\n", "\n").trim()
            if (normalized.isEmpty()) return emptyList()
            val bySeparator = normalized.split(Regex("(?m)^\\s*={3,}\\s*$"))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (bySeparator.size > 1) return bySeparator
            val marker = Regex("(?m)^---\\s*\\n")
            val indices = marker.findAll(normalized).map { it.range.first }.toList()
            if (indices.size >= 3) {
                val blocks = ArrayList<String>()
                var start = 0
                var i = 0
                while (i + 1 < indices.size) {
                    val end = if (i + 3 < indices.size) indices[i + 3] else normalized.length
                    blocks.add(normalized.substring(start, end).trim())
                    start = end
                    i += 3
                }
                if (blocks.isNotEmpty()) return blocks.filter { it.isNotEmpty() }
            }
            return listOf(normalized)
        }

    }

    fun skills(): Flow<List<SkillEntity>> = dao.observeAll()

    suspend fun listEnabled(): List<SkillEntity> = dao.listEnabled()

    suspend fun listAll(): List<SkillEntity> = dao.listAll()

    /**
     * 「磁盘是真理来源」版读取：先按技能文件夹同步一遍，再看数据库。
     *
     * 为什么必须有这个入口：以前 listEnabled() 只读数据库，而「文件夹 → 数据库」的同步
     * 只挂在「技能管理」页的按钮上。于是 Agent 把 SKILL.md 下载到 skills/<名字>/ 之后，
     * 技能**不会生效** —— 它只能 dump_screen + 打开 App 设置页去点「导入/同步」
     * （真机实测翻车：用户让它下载一个技能，它跑去操控自己的界面）。
     *
     * Agent 主循环与 use_skill 都走这个入口：**写进文件夹就生效**，不需要任何界面操作。
     * 扫不动（目录不可读）时退回数据库里的内容，绝不让一次 IO 失败挡住任务。
     */
    suspend fun listEnabledFresh(): List<SkillEntity> {
        runCatching { syncFromDisk() }
        return dao.listEnabled()
    }

    suspend fun findByName(name: String): SkillEntity? = dao.findByName(name)

    /** 新增/更新技能：先落数据库，再写技能文件夹（磁盘是真理来源，人工可直接改文件）。 */
    suspend fun upsert(skill: SkillEntity): Long {
        val id = if (skill.id == 0L) {
            dao.insert(skill)
        } else {
            dao.update(skill)
            skill.id
        }
        store.write(skill.name, skill.description, skill.content)
        return id
    }

    /** 删除技能：数据库索引 + 技能文件夹一起删。 */
    suspend fun delete(id: Long) {
        val row = dao.listAll().firstOrNull { it.id == id }
        dao.delete(id)
        row?.let { store.delete(it.name) }
    }

    suspend fun setEnabled(id: Long, enabled: Boolean) = dao.setEnabled(id, enabled)

    /** 技能文件夹的绝对路径（UI 展示给用户，方便手动放/删文件夹）。 */
    suspend fun folderPath(): String = store.rootPath()

    /**
     * 技能目录 → 数据库（磁盘是真理来源）：
     * - 老版本只存在数据库里的技能，第一次升级时先写成文件夹（一次性迁移）；
     * - 目录里新增/改了内容的 → 更新索引；目录里没有的 → 从索引里删掉（删文件夹 = 卸载技能）。
     * 目录不可读写时直接放弃，绝不拿空扫描结果去删记录。
     */
    suspend fun syncFromDisk(): Int {
        // 老版本把技能放在共享存储 /sdcard/MobileAgent/skills：先搬进 App 根目录
        AgentFolders.migrateLegacy(context, AgentFolders.SKILLS)
        val scan = store.scan()
        if (!scan.available) return 0
        val prefs = context.getSharedPreferences("skill_folders", Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_FOLDER_MIGRATED, false)) {
            val rows = dao.listAll()
            rows.forEach { store.write(it.name, it.description, it.content) }
            prefs.edit().putBoolean(KEY_FOLDER_MIGRATED, true).apply()
            if (rows.isNotEmpty()) return rows.size
        }
        val rows = dao.listAll()
        val byName = rows.associateBy { it.name.lowercase() }
        // APK 自带（assets/skills）的技能一律算「内置」；内置中文技能原有的标记保持不变
        val bundled = store.bundledNames()
        var changed = 0
        val now = System.currentTimeMillis()
        scan.items.forEach { disk ->
            val key = disk.name.lowercase()
            val existing = byName[key]
            val isBuiltin = key in bundled || existing?.builtin == true
            when {
                existing == null -> {
                    dao.insert(
                        SkillEntity(
                            name = disk.name,
                            description = disk.description,
                            content = disk.body,
                            enabled = true,
                            builtin = isBuiltin,
                            createdAt = now + changed,
                        ),
                    )
                    changed++
                }

                existing.description != disk.description ||
                    existing.content != disk.body ||
                    existing.builtin != isBuiltin -> {
                    dao.update(
                        existing.copy(
                            description = disk.description,
                            content = disk.body,
                            builtin = isBuiltin,
                        ),
                    )
                    changed++
                }
            }
        }
        val onDisk = scan.items.map { it.name.lowercase() }.toSet()
        rows.filter { it.name.lowercase() !in onDisk }.forEach {
            dao.delete(it.id)
            changed++
        }
        return changed
    }

    // ---------- 导入（兼容 Codex / Claude Code 的 SKILL.md 格式） ----------

    data class ImportResult(val imported: Int, val names: List<String>, val errors: List<String>)

    /**
     * 解析并导入 SKILL.md 内容。支持两种形态：
     * 1. 带 YAML frontmatter：
     *    ```
     *    ---
     *    name: pdf-tools
     *    description: When the user works with PDF files
     *    ---
     *    （正文，作为技能指令）
     *    ```
     * 2. 无 frontmatter：取第一个 `# 标题` 作为名称，全文作为指令。
     *
     * 也支持一次粘贴多个技能：用 `===` 分隔，或连续出现多个 frontmatter 块。
     */
    suspend fun importMarkdown(raw: String): ImportResult {
        val errors = ArrayList<String>()
        val names = ArrayList<String>()
        val blocks = splitSkillBlocks(raw)
        for ((index, block) in blocks.withIndex()) {
            val parsed = parseSkillBlock(block)
            if (parsed == null) {
                errors.add("第 ${index + 1} 段未识别出有效技能（缺少名称或正文）")
                continue
            }
            val (name, description, content) = parsed
            val existing = dao.findByName(name)
            if (existing != null) {
                // 同名技能：更新内容（导入覆盖），同时覆盖技能文件夹里的 SKILL.md
                dao.update(existing.copy(description = description, content = content))
                store.write(name, description, content)
                names.add("$name（已更新）")
            } else {
                dao.insert(
                    SkillEntity(
                        name = name,
                        description = description,
                        content = content,
                        enabled = true,
                        builtin = false,
                        createdAt = System.currentTimeMillis(),
                    ),
                )
                store.write(name, description, content)
                names.add(name)
            }
        }
        return ImportResult(names.size, names, errors)
    }

    /** 多个技能可以用 `===` 行分隔；否则整体作为一段。 */
    private fun splitSkillBlocks(raw: String): List<String> {
        val normalized = raw.replace("\r\n", "\n").trim()
        if (normalized.isEmpty()) return emptyList()
        val bySeparator = normalized.split(Regex("(?m)^\\s*={3,}\\s*$"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (bySeparator.size > 1) return bySeparator
        // 检测多段 frontmatter：从第二个 "---\nname:" 开始再切
        val blocks = ArrayList<String>()
        val marker = Regex("(?m)^---\\s*\\n")
        val indices = marker.findAll(normalized).map { it.range.first }.toList()
        if (indices.size >= 3) {
            // 每两个 --- 构成一个 frontmatter；按第三个 ---（即第二段开始）切分
            var start = 0
            var i = 0
            while (i + 1 < indices.size) {
                val end = if (i + 3 < indices.size) indices[i + 3] else normalized.length
                blocks.add(normalized.substring(start, end).trim())
                start = end
                i += 3
            }
            if (blocks.isNotEmpty()) return blocks.filter { it.isNotEmpty() }
        }
        return listOf(normalized)
    }
}
