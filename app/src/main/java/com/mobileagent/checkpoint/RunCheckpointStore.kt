package com.mobileagent.checkpoint

import android.content.Context
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 本轮任务改过的一个文件（检查点只服务于「回滚本轮」，不做版本历史）。 */
@Serializable
data class CheckpointEntry(
    /** 被写入/编辑的文件绝对路径。 */
    val path: String,
    /** 覆盖前的原内容备份路径（新建文件为 null —— 回滚=删除）。 */
    val backupPath: String? = null,
    /** 写之前文件是否已存在。 */
    val existedBefore: Boolean = true,
)

/** 一轮任务的检查点清单（每次用户发消息开跑时新建一份）。 */
@Serializable
data class RunManifest(
    val runId: String,
    val conversationId: Long,
    val startedAt: Long,
    /** 本轮开始前最后一条消息 id：对话回滚时保留它，删掉它之后的（=本轮的）消息。 */
    val lastMessageIdBefore: Long,
    val userText: String,
    val entries: List<CheckpointEntry> = emptyList(),
    val rolledBack: Boolean = false,
)

/**
 * 任务级检查点（对标 Cline / Gemini CLI / Claude Code 的 checkpoint+rewind）。
 *
 * 现有 `files/checkpoints/<会话>/<消息>/` 只是「覆盖前单文件备份」，用户拿不到入口、
 * 也不知道本轮总共改了什么，更没法一键恢复。这里在它之上补一层**本轮清单**：
 * - 每次任务开始 `begin()` 建一份 manifest；
 * - `write_file` / `edit_file` 每次成功写入后 `recordFile()` 记一条（复用已有备份路径）；
 * - 用户可回滚 **只文件 / 只对话 / 两者**：文件回滚把覆盖过的还原、新建的删掉；
 *   对话回滚删掉本轮产生的消息（保留用户那条，可直接重新发送）。
 *
 * 诚实边界：`run_shell` 命令改了什么是无法自动得知的（可能动任意路径），
 * 所以本轮清单只覆盖 KAI 自己的文件工具，界面上会明确写清，不做虚假承诺。
 */
object RunCheckpointStore {

    /** 每个会话最多保留几轮清单（旧清单自动清理，备份文件不跟着删——体积小且可能被引用）。 */
    private const val MAX_RUNS_PER_CONVERSATION = 10

    /** 单轮最多记多少个文件，防止异常任务把清单写爆。 */
    internal const val MAX_ENTRIES = 200

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private fun conversationDir(context: Context, conversationId: Long): File =
        File(File(context.filesDir, "runcheckpoints"), conversationId.toString())

    private fun manifestFile(context: Context, conversationId: Long, runId: String): File =
        File(conversationDir(context, conversationId), runId + ".json")

    /** 任务开始：建本轮清单（并清理过旧清单）。失败不影响任务本身。 */
    @Synchronized
    fun begin(
        context: Context,
        conversationId: Long,
        runId: String,
        lastMessageIdBefore: Long,
        userText: String,
    ): RunManifest? = runCatching {
        val manifest = RunManifest(
            runId = runId,
            conversationId = conversationId,
            startedAt = System.currentTimeMillis(),
            lastMessageIdBefore = lastMessageIdBefore,
            userText = userText.trim().take(500),
        )
        val dir = conversationDir(context, conversationId)
        dir.mkdirs()
        manifestFile(context, conversationId, runId).writeText(json.encodeToString(RunManifest.serializer(), manifest))
        pruneOldRuns(context, conversationId)
        manifest
    }.getOrNull()

    /** 一次写入成功后记录一条；同一路径多次改动时，保留**第一次**的备份（那才是本轮开始前的原内容）。 */
    @Synchronized
    fun recordFile(
        context: Context,
        conversationId: Long?,
        runId: String?,
        path: String,
        backupPath: String?,
        existedBefore: Boolean,
    ) {
        if (conversationId == null || runId.isNullOrBlank()) return
        runCatching {
            val file = manifestFile(context, conversationId, runId)
            val manifest = if (file.isFile) {
                runCatching { json.decodeFromString(RunManifest.serializer(), file.readText()) }.getOrNull()
            } else {
                null
            } ?: return
            if (!shouldRecord(manifest.entries, path)) return
            val next = manifest.copy(
                entries = manifest.entries + CheckpointEntry(path, backupPath, existedBefore),
            )
            file.writeText(json.encodeToString(RunManifest.serializer(), next))
        }
    }

    /** 最近一轮（未回滚）的清单。 */
    fun latest(context: Context, conversationId: Long): RunManifest? = runCatching {
        conversationDir(context, conversationId).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".json") }
            ?.mapNotNull { f ->
                runCatching { json.decodeFromString(RunManifest.serializer(), f.readText()) }.getOrNull()
            }
            ?.filter { !it.rolledBack }
            ?.maxByOrNull { it.startedAt }
    }.getOrNull()

    /** 纯逻辑：回滚顺序 = 反向（后改的先还原，保证同一路径的中间状态正确）。 */
    internal fun rollbackOrder(entries: List<CheckpointEntry>): List<CheckpointEntry> = entries.asReversed()

    /** 纯逻辑：同一路径只记第一次（打开前的原内容才是回滚依据）；超过上限不再记。 */
    internal fun shouldRecord(entries: List<CheckpointEntry>, path: String): Boolean =
        entries.size < MAX_ENTRIES && entries.none { it.path == path }

    /** 给界面用的摘要；没有可回滚内容时返回 null。 */
    fun summarize(context: Context, conversationId: Long): Summary? {
        val manifest = latest(context, conversationId) ?: return null
        return Summary(
            runId = manifest.runId,
            conversationId = manifest.conversationId,
            filesChanged = manifest.entries.size,
            userText = manifest.userText,
            startedAt = manifest.startedAt,
            lastMessageIdBefore = manifest.lastMessageIdBefore,
        )
    }

    /** 标记为已回滚：清单保留（审计），但界面不再显示「可回滚」。 */
    @Synchronized
    fun markRolledBack(context: Context, conversationId: Long, runId: String) {
        runCatching {
            val file = manifestFile(context, conversationId, runId)
            if (!file.isFile) return
            val manifest = json.decodeFromString(RunManifest.serializer(), file.readText())
            file.writeText(
                json.encodeToString(RunManifest.serializer(), manifest.copy(rolledBack = true)),
            )
        }
    }

    data class Summary(
        val runId: String,
        val conversationId: Long,
        val filesChanged: Int,
        val userText: String,
        val startedAt: Long,
        val lastMessageIdBefore: Long,
    )

    data class FileRollbackResult(
        val restored: Int,
        val deleted: Int,
        val failed: List<String>,
    ) {
        val ok: Boolean get() = failed.isEmpty()
        fun describe(): String = buildString {
            append("已恢复 ").append(restored).append(" 个文件")
            if (deleted > 0) append("，删除 ").append(deleted).append(" 个本轮新建的文件")
            if (failed.isNotEmpty()) {
                append("；").append(failed.size).append(" 个失败：")
                append(failed.take(3).joinToString("、"))
                if (failed.size > 3) append(" 等")
            }
        }
    }

    /** 单文件回滚结果（聊天里 apply_patch/write_file 工具卡上的「回滚此文件」）。 */
    data class SingleFileRollbackResult(
        val path: String,
        val restored: Boolean,
        val deleted: Boolean,
        val error: String? = null,
    ) {
        val ok: Boolean get() = error == null
        fun describe(): String = when {
            error != null -> "回滚失败：$error"
            restored -> "已恢复 $path"
            deleted -> "已删除本轮新建的 $path"
            else -> "没有可回滚的改动：$path"
        }
    }

    /** 在最近几轮 manifest 中找包含某路径的最近一轮（工具卡回滚是历史消息，不能只看 latest）。 */
    internal fun findEntryForPath(
        manifests: List<RunManifest>,
        path: String,
    ): Pair<RunManifest, CheckpointEntry>? {
        val targetCanonical = runCatching { File(path).canonicalPath }.getOrElse { File(path).absolutePath }
        fun matches(entry: CheckpointEntry): Boolean =
            runCatching { File(entry.path).canonicalPath }
                .getOrElse { File(entry.path).absolutePath } == targetCanonical
        return manifests.sortedByDescending { it.startedAt }.firstNotNullOfOrNull { manifest ->
            manifest.entries.firstOrNull(::matches)?.let { manifest to it }
        }
    }

    /** 回滚单个文件（只回滚包含该文件检查点的最近一轮的第一次改动）。 */
    @Synchronized
    fun rollbackFile(context: Context, conversationId: Long, path: String): SingleFileRollbackResult? {
        // 工具卡是历史消息，点回滚时可能已经开始了别的任务；只看 latest 会报"没有检查点"。
        // 因此按时间倒序扫描最近几轮 manifest，找包含这个文件的最近一轮。
        val manifests = conversationDir(context, conversationId).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".json") }
            ?.mapNotNull { f ->
                runCatching { json.decodeFromString(RunManifest.serializer(), f.readText()) }.getOrNull()
            }
            ?.filter { !it.rolledBack }
            .orEmpty()
        val (manifest, entry) = findEntryForPath(manifests, path)
            ?: return SingleFileRollbackResult(path, restored = false, deleted = false, error = "没有这个文件的检查点")
        val outcome = runCatching {
            val target = File(entry.path)
            if (entry.existedBefore) {
                val backup = entry.backupPath?.let(::File)
                if (backup == null || !backup.isFile) {
                    SingleFileRollbackResult(entry.path, false, false, "备份文件不存在，无法恢复")
                } else {
                    target.parentFile?.mkdirs()
                    backup.copyTo(target, overwrite = true)
                    SingleFileRollbackResult(entry.path, restored = true, deleted = false)
                }
            } else {
                if (target.exists()) {
                    if (target.delete()) SingleFileRollbackResult(entry.path, false, deleted = true)
                    else SingleFileRollbackResult(entry.path, false, false, "删除新建文件失败")
                } else {
                    SingleFileRollbackResult(entry.path, false, deleted = true)
                }
            }
        }.getOrElse {
            SingleFileRollbackResult(entry.path, false, false, it.message ?: it.javaClass.simpleName)
        }
        if (outcome.ok) {
            // 从清单移除，避免同一文件被回滚两次 / 汇总里继续计数
            val remaining = manifest.entries.filterNot { it === entry }
            runCatching {
                val file = manifestFile(context, conversationId, manifest.runId)
                if (remaining.isEmpty()) {
                    file.writeText(
                        json.encodeToString(RunManifest.serializer(), manifest.copy(entries = emptyList(), rolledBack = true)),
                    )
                } else {
                    file.writeText(
                        json.encodeToString(RunManifest.serializer(), manifest.copy(entries = remaining)),
                    )
                }
            }
        }
        return outcome
    }

    /** 回滚文件：反向遍历（后改的先还原），覆盖过的写回备份，新建的删除。 */
    @Synchronized
    fun rollbackFiles(context: Context, conversationId: Long): FileRollbackResult? {
        val manifest = latest(context, conversationId) ?: return null
        var restored = 0
        var deleted = 0
        val failed = ArrayList<String>()
        rollbackOrder(manifest.entries).forEach { entry ->
            runCatching {
                val target = File(entry.path)
                if (entry.existedBefore) {
                    val backup = entry.backupPath?.let(::File)
                    if (backup == null || !backup.isFile) {
                        failed.add(entry.path)
                    } else {
                        target.parentFile?.mkdirs()
                        backup.copyTo(target, overwrite = true)
                        restored++
                    }
                } else {
                    if (target.exists()) {
                        if (target.delete()) deleted++ else failed.add(entry.path)
                    }
                }
            }.onFailure { failed.add(entry.path) }
        }
        return FileRollbackResult(restored, deleted, failed)
    }

    /** 只清清单（对话回滚/放弃回滚时用），备份文件留给已有路径引用。 */
    @Synchronized
    fun forget(context: Context, conversationId: Long, runId: String) {
        runCatching { manifestFile(context, conversationId, runId).delete() }
    }

    private fun pruneOldRuns(context: Context, conversationId: Long) {
        val files = conversationDir(context, conversationId).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".json") }
            ?: return
        if (files.size <= MAX_RUNS_PER_CONVERSATION) return
        files.sortedByDescending { it.lastModified() }
            .drop(MAX_RUNS_PER_CONVERSATION)
            .forEach { it.delete() }
    }
}
