package com.mobileagent.cases

import android.content.Context
import android.os.Environment
import com.mobileagent.guides.CaseTemplate
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * 一条证据（逆向/安全任务的工作台记录）。
 *
 * 为什么需要它（专业逆向的第一要求）：结论必须**可复现、可交付**。
 * 以前任务做完，命令、截图、hash 全散在聊天里；现在每步都落盘成证据链，
 * 结束时一键生成报告（谁、对什么、做了什么、得到什么、风险如何）。
 */
data class CaseEvidence(
    val at: Long,
    val kind: String,
    val title: String,
    val detail: String = "",
    val path: String? = null,
    val sha256: String? = null,
    val size: Long? = null,
)

/** 案件元数据（case.json）。 */
data class CaseMeta(
    val id: String,
    val name: String,
    val kind: String,
    val createdAt: Long,
    val target: String? = null,
)

/** 纯格式逻辑（不碰 Android，可单测）。 */
object CaseFormat {

    /** 文件名安全化：保留中英文/数字/._-，其余换下划线（与 AgentFolders 同规则）。 */
    fun safeName(raw: String): String {
        val cleaned = raw.trim()
            .map { ch -> if (ch.isLetterOrDigit() || ch == '-' || ch == '_' || ch == '.') ch else '_' }
            .joinToString("")
            .trim('.', '_', ' ')
            .take(60)
        return cleaned.ifBlank { "case" }
    }

    /** 生成案件 id：时间 + 名字，天然按时间排序。 */
    fun caseId(now: Long, name: String): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(now))
        return "$stamp-${safeName(name)}"
    }

    fun formatTime(at: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(at))

    /**
     * 生成报告 Markdown。
     *
     * 结构由模板决定（标题文案来自云端 Guide Pack；缺失时用 [CaseTemplate.FALLBACK] 的中性标题）：
     * 标题 → 基本信息 → 摘要 → 详情 → 说明 → 记录。
     */
    fun renderReport(
        meta: CaseMeta,
        evidence: List<CaseEvidence>,
        summary: String,
        conclusion: String,
        risk: String,
        generatedAt: Long,
        template: CaseTemplate = CaseTemplate.FALLBACK,
    ): String {
        val tpl = template.resolved()
        val sb = StringBuilder()
        sb.appendLine("# ${meta.name}（${meta.kind}）")
        sb.appendLine()
        sb.appendLine("- 案件目录：`${meta.id}`")
        sb.appendLine("- 目标：${meta.target?.takeIf { it.isNotBlank() } ?: "（未填写）"}")
        sb.appendLine("- 开始时间：${formatTime(meta.createdAt)}")
        sb.appendLine("- 报告生成：${formatTime(generatedAt)}")
        sb.appendLine("- 证据条数：${evidence.size}")
        sb.appendLine()
        sb.appendLine(tpl.summaryHeading)
        sb.appendLine()
        sb.appendLine(summary.trim().ifBlank { "（未填写）" })
        sb.appendLine()
        sb.appendLine(tpl.conclusionHeading)
        sb.appendLine()
        sb.appendLine(conclusion.trim().ifBlank { "（未填写）" })
        sb.appendLine()
        sb.appendLine(tpl.riskHeading)
        sb.appendLine()
        sb.appendLine(risk.trim().ifBlank { "（未填写）" })
        sb.appendLine()
        sb.appendLine(tpl.evidenceHeading)
        sb.appendLine()
        if (evidence.isEmpty()) {
            sb.appendLine("（无）")
        } else {
            sb.appendLine("| # | 时间 | 类型 | 标题 | 详情 / 附件 |")
            sb.appendLine("|---|---|---|---|---|")
            evidence.forEachIndexed { i, e ->
                val extra = buildString {
                    if (e.detail.isNotBlank()) append(e.detail.replace("\n", "<br>").take(600))
                    e.path?.let {
                        if (isNotEmpty()) append("<br>")
                        append("`").append(it).append("`")
                        e.size?.let { s -> append(" (").append(s).append(" B)") }
                        e.sha256?.let { h -> append("<br>SHA-256: `").append(h).append("`") }
                    }
                }
                sb.appendLine("| ${i + 1} | ${formatTime(e.at)} | ${e.kind} | ${e.title} | $extra |")
            }
        }
        sb.appendLine()
        sb.appendLine("---")
        if (tpl.footer.isNotBlank()) sb.appendLine(tpl.footer)
        return sb.toString()
    }
}

/**
 * 案件工作区存储：`<共享存储>/KAI/cases/<id>/`，包含
 * - `case.json` 元数据
 * - `evidence.jsonl` 证据链（一行一条，可增量追加）
 * - `report.md` 结束时的报告
 * - 分析过程中落盘的文件（apk_info.txt、diff.json 等）
 *
 * 共享存储不可写时自动降级到 App 专属外部目录/内部目录。
 */
@Singleton
class CaseStore @Inject constructor(
    @ApplicationContext private val context: Context,
    private val json: Json,
    /** 云端业务文案包（防拆包）：报告模板文案从这里取；未加载用极简中性模板。 */
    private val guides: com.mobileagent.guides.GuidePackRepository,
) {

    private val prefs = context.getSharedPreferences("case_workspace", Context.MODE_PRIVATE)

    fun root(): File {
        val shared = File(Environment.getExternalStorageDirectory(), "KAI/cases")
        if (ensureWritable(shared)) return shared
        val external = context.getExternalFilesDir(null)?.let { File(it, "cases") }
        if (external != null && ensureWritable(external)) return external
        val internal = File(context.filesDir, "cases")
        internal.mkdirs()
        return internal
    }

    private fun ensureWritable(dir: File): Boolean = runCatching {
        if (!dir.isDirectory && !dir.mkdirs()) return false
        val probe = File(dir, ".probe")
        probe.writeText("ok")
        probe.delete()
        true
    }.getOrDefault(false)

    /** 当前案件 key 按会话隔离（审计 P0：全局 key 会让并行会话互相串案）。 */
    private fun caseKey(): String =
        "current_id_" + (com.mobileagent.tools.RunContextHolder.conversationId ?: 0L)

    /** 当前案件 id（原始值，供 self_test 保存/恢复）。 */
    fun currentRawId(): String? = prefs.getString(caseKey(), null) ?: prefs.getString("current_id", null)

    /** 恢复/清空当前案件指针（self_test 用）。 */
    fun restoreCurrent(id: String?) {
        if (id == null) prefs.edit().remove(caseKey()).apply()
        else prefs.edit().putString(caseKey(), id).apply()
    }

    /** 当前案件（跨进程重启保留）；没有则 null。 */
    fun current(): CaseMeta? {
        val id = currentRawId() ?: return null
        val dir = File(root(), id)
        val metaFile = File(dir, "case.json")
        if (!metaFile.isFile) return null
        return runCatching { parseMeta(json.parseToJsonElement(metaFile.readText()).jsonObject, id) }.getOrNull()
    }

    fun currentDir(): File? = current()?.let { File(root(), it.id) }

    /** 新建案件并设为当前。同名同秒会复用？不：追加序号避免覆盖。 */
    fun start(name: String, kind: String, target: String?): CaseMeta {
        val now = System.currentTimeMillis()
        var id = CaseFormat.caseId(now, name)
        var dir = File(root(), id)
        var seq = 2
        while (dir.exists()) {
            id = "${CaseFormat.caseId(now, name)}-$seq"
            dir = File(root(), id)
            seq++
        }
        dir.mkdirs()
        val meta = CaseMeta(id = id, name = name.trim().ifBlank { "未命名案件" }, kind = kind, createdAt = now, target = target)
        File(dir, "case.json").writeText(metaJson(meta).toString())
        prefs.edit().putString(caseKey(), id).apply()
        append(CaseEvidence(now, "case", "案件开始", "目标：${target ?: "未填写"}"))
        return meta
    }

    /** 追加一条证据（自动补文件 hash/大小）。返回落盘后的证据。 */
    fun append(evidence: CaseEvidence): CaseEvidence {
        val meta = current() ?: return evidence
        val dir = File(root(), meta.id)
        if (!dir.isDirectory) dir.mkdirs()
        val file = evidence.path?.let { File(it) }
        val hashed = if (file != null && file.isFile) {
            evidence.copy(
                size = file.length(),
                sha256 = evidence.sha256 ?: sha256Of(file),
            )
        } else {
            evidence
        }
        File(dir, "evidence.jsonl").appendText(evidenceJson(hashed).toString() + "\n")
        return hashed
    }

    fun evidence(): List<CaseEvidence> {
        val dir = currentDir() ?: return emptyList()
        val f = File(dir, "evidence.jsonl")
        if (!f.isFile) return emptyList()
        return f.readLines().mapNotNull { line ->
            runCatching { parseEvidence(json.parseToJsonElement(line).jsonObject) }.getOrNull()
        }
    }

    /** 结束当前案件：写 report.md，清空当前指针。返回 (报告文件, 报告文本)。 */
    fun finish(summary: String, conclusion: String, risk: String): Pair<File, String>? {
        val meta = current() ?: return null
        val dir = File(root(), meta.id)
        // 报告模板文案由云端下发（Guide Pack）；未加载时用极简中性模板（不含业务文案）
        runCatching { guides.requestRefreshIfNeeded() }
        val text = CaseFormat.renderReport(
            meta = meta,
            evidence = evidence(),
            summary = summary,
            conclusion = conclusion,
            risk = risk,
            generatedAt = System.currentTimeMillis(),
            template = com.mobileagent.guides.GuidePackRuntime.caseTemplate(),
        )
        val report = File(dir, "report.md")
        report.writeText(text)
        // 同时保留一份 case.json 里的结束信息，方便以后程序读取
        runCatching {
            File(dir, "case.json").writeText(
                metaJson(meta).toMutableMap().let { map ->
                    JsonObject(
                        map + mapOf(
                            "finishedAt" to JsonPrimitive(System.currentTimeMillis()),
                            "risk" to JsonPrimitive(risk),
                            "report" to JsonPrimitive(report.absolutePath),
                        ),
                    )
                }.toString(),
            )
        }
        prefs.edit().remove(caseKey()).apply()
        return report to text
    }

    /** 把一段文本落盘到当前案件目录（分析输出/日志等）。 */
    fun saveText(name: String, text: String): File? {
        val dir = currentDir() ?: return null
        val f = File(dir, CaseFormat.safeName(name) + ".txt")
        f.writeText(text)
        return f
    }

    /** 把脚本/模板落盘到当前案件目录（保留扩展名，例如 Frida 的 .js）。 */
    fun saveScript(fileName: String, text: String): File? {
        val dir = currentDir() ?: return null
        val base = fileName.trim().ifBlank { "script.js" }
        val safe = base.replace(Regex("""[\\/:*?"<>|]"""), "_").take(120)
        val f = File(dir, if (safe.endsWith(".js")) safe else "$safe.js")
        f.writeText(text)
        return f
    }

    /** 落盘任意扩展名的产物（hooks.jsonl / .har / .json 等），文件名保留扩展名。 */
    fun saveRaw(fileName: String, text: String): File? {
        val dir = currentDir() ?: return null
        val base = fileName.trim().ifBlank { "artifact.bin" }
        val safe = base.replace(Regex("""[\\/:*?"<>|]"""), "_").take(120)
        val f = File(dir, safe)
        f.writeText(text)
        return f
    }

    /** 案件列表项（UI 用：不读全量证据，只给摘要）。 */
    data class CaseListItem(
        val meta: CaseMeta,
        val dir: File,
        val finished: Boolean,
        val reportFile: File?,
        val evidenceCount: Int,
    )

    /** 列出案件目录（按开始时间倒序，最多 100 个）。 */
    fun listCases(limit: Int = 100): List<CaseListItem> {
        val root = root()
        val dirs = root.listFiles { f -> f.isDirectory } ?: return emptyList()
        return dirs.mapNotNull { dir ->
            val metaFile = File(dir, "case.json")
            if (!metaFile.isFile) return@mapNotNull null
            val meta = runCatching { parseMeta(json.parseToJsonElement(metaFile.readText()).jsonObject, dir.name) }.getOrNull()
                ?: return@mapNotNull null
            val evFile = File(dir, "evidence.jsonl")
            val count = evFile.takeIf { it.isFile }?.useLines { it.count() } ?: 0
            val report = File(dir, "report.md").takeIf { it.isFile }
            CaseListItem(meta, dir, finished = report != null, reportFile = report, evidenceCount = count)
        }.sortedByDescending { it.meta.createdAt }.take(limit)
    }

    /** 读取某案件证据链（详情页）。 */
    fun evidenceOf(id: String): List<CaseEvidence> {
        val f = File(File(root(), id), "evidence.jsonl")
        if (!f.isFile) return emptyList()
        return f.useLines { lines ->
            lines.mapNotNull { line ->
                runCatching { parseEvidence(json.parseToJsonElement(line).jsonObject) }.getOrNull()
            }.toList()
        }
    }

    fun reportOf(id: String): File? = File(File(root(), id), "report.md").takeIf { it.isFile }

    private fun metaJson(meta: CaseMeta): JsonObject = buildJsonObject {
        put("id", meta.id)
        put("name", meta.name)
        put("kind", meta.kind)
        put("createdAt", meta.createdAt)
        put("target", meta.target ?: "")
    }

    private fun evidenceJson(e: CaseEvidence): JsonObject = buildJsonObject {
        put("at", e.at)
        put("kind", e.kind)
        put("title", e.title)
        put("detail", e.detail)
        e.path?.let { put("path", it) }
        e.sha256?.let { put("sha256", it) }
        e.size?.let { put("size", it) }
    }

    private fun parseMeta(o: JsonObject, fallbackId: String): CaseMeta = CaseMeta(
        id = o["id"]?.jsonPrimitive?.content ?: fallbackId,
        name = o["name"]?.jsonPrimitive?.content.orEmpty(),
        kind = o["kind"]?.jsonPrimitive?.content.orEmpty(),
        createdAt = o["createdAt"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L,
        target = o["target"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
    )

    private fun parseEvidence(o: JsonObject): CaseEvidence = CaseEvidence(
        at = o["at"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L,
        kind = o["kind"]?.jsonPrimitive?.content.orEmpty(),
        title = o["title"]?.jsonPrimitive?.content.orEmpty(),
        detail = o["detail"]?.jsonPrimitive?.content.orEmpty(),
        path = o["path"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
        sha256 = o["sha256"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
        size = o["size"]?.jsonPrimitive?.content?.toLongOrNull(),
    )

    private fun sha256Of(file: File): String? = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }.getOrNull()
}
