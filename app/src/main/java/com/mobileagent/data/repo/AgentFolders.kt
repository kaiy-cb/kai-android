package com.mobileagent.data.repo

import android.content.Context
import android.os.Environment
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * 技能 / MCP 的“一个东西一个文件夹”存储约定（磁盘是真理来源，数据库只当索引）：
 *
 *     /sdcard/KAI/skills/<技能名>/SKILL.md      ← 放进去=安装，改文件=修改，删文件夹=卸载
 *     /sdcard/KAI/mcp/<名字>/server.json
 *   （老版本用的是 /sdcard/MobileAgent/...，首次启动会自动搬过来）
 *
 * 共享存储没权限（未授予“所有文件访问”）时自动降级到应用专属目录：
 *     /sdcard/Android/data/<包名>/files/skills、/sdcard/Android/data/<包名>/files/mcp
 * 再不行落到内部目录 filesDir。UI 里会把**实际生效的路径**显示出来。
 */
object AgentFolders {
    const val DIR_NAME = "KAI"

    /** 历史目录名（老版本叫 MobileAgent）：只在一次性搬迁时读。 */
    private val LEGACY_DIR_NAMES = listOf("MobileAgent")
    const val SKILLS = "skills"
    const val MCP = "mcp"
    const val SKILL_FILE = "SKILL.md"
    const val SERVER_FILE = "server.json"

    /** 云端内容同步的偏好文件名与「受管技能」键：ContentSyncRepository 写、SkillStore 读。 */
    const val PREFS_CONTENT_SYNC = "content_sync"
    const val KEY_MANAGED_SKILLS = "skills_managed"

    /** 文件名安全化：保留中英文/数字/._-，其余换成下划线。纯函数，可单测。 */
    fun safeName(raw: String): String {
        val cleaned = raw.trim()
            .map { ch -> if (ch.isLetterOrDigit() || ch == '-' || ch == '_' || ch == '.') ch else '_' }
            .joinToString("")
            .trim('.', '_', ' ')
            .take(60)
        return cleaned.ifBlank { "unnamed" }
    }

    /** 技能根目录：App 自己的根目录（/data/data/<包名>/files/skills）。 */
    fun skillsRoot(context: Context): File = rootFor(context, SKILLS)

    /** MCP 根目录：App 自己的根目录（/data/data/<包名>/files/mcp）。 */
    fun mcpRoot(context: Context): File = rootFor(context, MCP)

    private fun rootFor(context: Context, leaf: String): File {
        val dir = File(context.filesDir, leaf)
        if (!dir.isDirectory) dir.mkdirs()
        return dir
    }

    /** 旧版本放在共享存储里的目录（/sdcard/MobileAgent/...）：只在搬迁时读一次。 */
    fun legacyRoot(context: Context, leaf: String): File =
        File(Environment.getExternalStorageDirectory(), DIR_NAME + File.separator + leaf)

    /** 老版本的共享目录（/sdcard/MobileAgent/...）。 */
    private fun legacyRoots(leaf: String): List<File> =
        LEGACY_DIR_NAMES.map { File(Environment.getExternalStorageDirectory(), it + File.separator + leaf) }

    /**
     * 把旧目录（共享存储）里的东西搬进 App 根目录。目标目录非空就什么都不做。
     * 返回搬过来的条目数。搬完旧目录保持原样（不删，万一要回退）。
     */
    fun migrateLegacy(context: Context, leaf: String): Int {
        val target = rootFor(context, leaf)
        if (target.list()?.isNotEmpty() == true) return 0
        // 新目录名（KAI）也要试一遍，老目录名（MobileAgent）排在后面
        val legacy = (listOf(legacyRoot(context, leaf)) + legacyRoots(leaf)).firstOrNull { it.isDirectory } ?: return 0
        var moved = 0
        com.mobileagent.util.SafeFiles.listFiles(legacy)?.forEach { src ->
            val dst = File(target, src.name)
            val ok = runCatching {
                if (src.isDirectory) {
                    src.copyRecursively(dst, overwrite = false)
                } else {
                    src.copyTo(dst, overwrite = false)
                }
                true
            }.getOrDefault(false)
            if (ok) moved++
        }
        return moved
    }
}

/**
 * 没设置工作区时的「KAI 家目录」：Agent 的相对路径、临时文件和生成的文件统一落在这里，
 * 不再散落在 /sdcard 根目录（用户反馈：文件到处乱生成）。
 *
 * - 基准目录：/sdcard/KAI（用户可见，需要「所有文件访问」或 root）；
 * - 没权限时自动退到 App 专属外部目录，保证工具仍可用；
 * - 每个会话一个子目录，方便整个删、也避免不同任务互相覆盖。
 */
object KaiHome {
    const val NAME = "KAI"
    const val SESSIONS = "sessions"

    /** 家目录根（/sdcard/KAI，或 App 专属目录下的 KAI）。 */
    fun base(context: Context): File {
        val shared = File(Environment.getExternalStorageDirectory(), NAME)
        if (shared.isDirectory || runCatching { shared.mkdirs() }.getOrDefault(false)) return shared
        val ext = context.getExternalFilesDir(null) ?: context.filesDir
        return File(ext, NAME).also { runCatching { it.mkdirs() } }
    }

    /** 某会话的家目录：KAI/sessions/<会话 id>。 */
    fun sessionDir(context: Context, conversationId: Long?): File =
        File(File(base(context), SESSIONS), conversationId?.toString() ?: "default")
            .also { runCatching { it.mkdirs() } }

    /** 某会话家目录的绝对路径（给 Agent / 提示词用）。 */
    fun sessionPath(context: Context, conversationId: Long?): String =
        sessionDir(context, conversationId).absolutePath
}

/** 从磁盘读出来的一个技能。 */
data class DiskSkill(val name: String, val description: String, val body: String, val dir: File)

/** 一次技能目录扫描的结果；available=false 表示目录不可读写（此时绝不能拿它去删数据库记录）。 */
data class SkillScan(val root: File, val available: Boolean, val items: List<DiskSkill>)

/** SKILL.md 的生成/解析（解析复用 [SkillRepository.parseSkillBlock]，纯粹部分可单测）。 */
object SkillFile {
    fun render(name: String, description: String, body: String): String = buildString {
        append("---\n")
        append("name: ").append(name).append('\n')
        append("description: ").append(description).append('\n')
        append("---\n\n")
        append(body.trim()).append('\n')
    }
}

@Singleton
class SkillStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    /** 技能根目录（绝对路径，UI 展示用）。 */
    suspend fun rootPath(): String = withContext(Dispatchers.IO) { AgentFolders.skillsRoot(context).absolutePath }

    /**
     * 云端下发的（受管）技能名字集合：这些在界面上要标成「内置」。
     *
     * 内容不随 APK 分发（防拆包）——名字表由 ContentSyncRepository 在同步技能包时写入，
     * 这里只负责读。全新安装、尚未登录同步过 → 空集（技能目录里出现的都算用户自己的）。
     */
    suspend fun bundledNames(): Set<String> = withContext(Dispatchers.IO) {
        context.getSharedPreferences(AgentFolders.PREFS_CONTENT_SYNC, Context.MODE_PRIVATE)
            .getStringSet(AgentFolders.KEY_MANAGED_SKILLS, emptySet())
            .orEmpty()
            .toSet()
    }

    /**
     * 扫描技能目录：支持两种形态——
     * 1) 一个文件夹一个技能：`<root>/<名字>/SKILL.md`（Codex 约定，推荐）
     * 2) 直接丢一个 Markdown 文件：`<root>/<名字>.md`
     */
    suspend fun scan(): SkillScan = withContext(Dispatchers.IO) {
        val root = AgentFolders.skillsRoot(context)
        val ready = root.isDirectory || root.mkdirs()
        if (!ready) return@withContext SkillScan(root, available = false, items = emptyList())
        val items = ArrayList<DiskSkill>()
        com.mobileagent.util.SafeFiles.listFiles(root)?.sortedBy { it.name }?.forEach { child ->
            if (child.isDirectory) {
                val md = File(child, AgentFolders.SKILL_FILE)
                if (md.isFile) readSkill(md)?.let { items.add(it) }
            } else if (child.isFile && child.extension.equals("md", ignoreCase = true)) {
                readSkill(child)?.let { items.add(it) }
            }
        }
        SkillScan(root, available = true, items = items)
    }

    /** 写一个技能文件夹（同名覆盖）。 */
    suspend fun write(name: String, description: String, body: String): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                val root = AgentFolders.skillsRoot(context)
                val dir = File(root, AgentFolders.safeName(name))
                if (!dir.isDirectory && !dir.mkdirs()) throw IllegalStateException("无法创建目录：" + dir.absolutePath)
                val file = File(dir, AgentFolders.SKILL_FILE)
                file.writeText(SkillFile.render(name, description, body))
                file
            }
        }

    /** 删一个技能（文件夹 + 同名单文件形态）。 */
    suspend fun delete(name: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val root = AgentFolders.skillsRoot(context)
            val safe = AgentFolders.safeName(name)
            val byDir = File(root, safe).deleteRecursively()
            val byFile = File(root, safe + ".md").delete()
            byDir || byFile
        }.getOrDefault(false)
    }

    private fun readSkill(file: File): DiskSkill? {
        val text = runCatching { file.readText() }.getOrNull() ?: return null
        val parsed = SkillRepository.parseSkillBlock(text) ?: return null
        val (name, description, body) = parsed
        return DiskSkill(name, description, body, file.parentFile ?: file)
    }
}

/** mcp/<名字>/server.json 的内容（人工可读可改）。 */
@Serializable
data class McpServerFile(
    val name: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val allowPrivate: Boolean = false,
    val enabled: Boolean = true,
    /** 一眼看懂这服务能干嘛（关闭时也要让 Agent 知道要不要开它）。 */
    val description: String = "",
)

data class McpScan(val root: File, val available: Boolean, val items: List<McpServerFile>)

@Singleton
class McpStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val fileJson = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    suspend fun rootPath(): String = withContext(Dispatchers.IO) { AgentFolders.mcpRoot(context).absolutePath }

    /** 扫描 MCP 目录：`<root>/<名字>/server.json`，也接受根目录下直接的 `*.json`。 */
    suspend fun scan(): McpScan = withContext(Dispatchers.IO) {
        val root = AgentFolders.mcpRoot(context)
        val ready = root.isDirectory || root.mkdirs()
        if (!ready) return@withContext McpScan(root, available = false, items = emptyList())
        val items = ArrayList<McpServerFile>()
        com.mobileagent.util.SafeFiles.listFiles(root)?.sortedBy { it.name }?.forEach { child ->
            val candidate = when {
                child.isDirectory -> File(child, AgentFolders.SERVER_FILE)
                child.isFile && child.extension.equals("json", ignoreCase = true) -> child
                else -> null
            }
            if (candidate != null && candidate.isFile) readServer(candidate)?.let { items.add(it) }
        }
        McpScan(root, available = true, items = items)
    }

    suspend fun write(
        name: String,
        url: String,
        headers: Map<String, String>,
        allowPrivate: Boolean,
        enabled: Boolean,
        description: String = "",
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val root = AgentFolders.mcpRoot(context)
            val dir = File(root, AgentFolders.safeName(name))
            if (!dir.isDirectory && !dir.mkdirs()) throw IllegalStateException("无法创建目录：" + dir.absolutePath)
            val file = File(dir, AgentFolders.SERVER_FILE)
            file.writeText(
                fileJson.encodeToString(
                    McpServerFile.serializer(),
                    McpServerFile(name, url, headers, allowPrivate, enabled, description),
                ) + "\n",
            )
            file
        }
    }

    suspend fun delete(name: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val root = AgentFolders.mcpRoot(context)
            val safe = AgentFolders.safeName(name)
            val byDir = File(root, safe).deleteRecursively()
            val byFile = File(root, safe + ".json").delete()
            byDir || byFile
        }.getOrDefault(false)
    }

    private fun readServer(file: File): McpServerFile? {
        val text = runCatching { file.readText() }.getOrNull() ?: return null
        val parsed = runCatching { fileJson.decodeFromString(McpServerFile.serializer(), text) }.getOrNull()
        val base = parsed ?: return null
        // 名字以文件/文件夹为准（改名=改文件夹名），URL 为空视为无效条目
        val fallback = if (file.name == AgentFolders.SERVER_FILE) file.parentFile?.name.orEmpty() else file.nameWithoutExtension
        val name = base.name.ifBlank { fallback }
        if (name.isBlank() || base.url.isBlank()) return null
        return base.copy(name = name)
    }
}
