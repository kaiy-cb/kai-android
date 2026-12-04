package com.mobileagent.tools.web

import android.content.Context
import com.mobileagent.cases.CaseEvidence
import com.mobileagent.cases.CaseStore
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * HTML 结构抽取与 diff（纯逻辑，可单测）：把页面归一化成「标签 + id/class/role/aria」节点，
 * 用于前端改动的结构级验证（像素 diff 看不出的 DOM 变化，这里能看出来）。
 */
object HtmlStructure {

    private val TAG = Regex("""<([a-zA-Z][a-zA-Z0-9-]*)([^>]*)>""")
    private val ATTR = Regex("""([a-zA-Z_:][-a-zA-Z0-9_:.]*)\s*=\s*["']([^"']*)["']""")
    private val SKIP = setOf("script", "style", "meta", "link", "br", "hr", "img", "input", "source")

    /** 返回规范化节点键（去重、保持文档顺序）。 */
    fun nodes(html: String, limit: Int = 4000): List<String> {
        val out = LinkedHashSet<String>()
        TAG.findAll(html).forEach { m ->
            val tag = m.groupValues[1].lowercase()
            if (tag in SKIP) return@forEach
            val attrs = LinkedHashMap<String, String>()
            ATTR.findAll(m.groupValues[2]).forEach { a -> attrs[a.groupValues[1].lowercase()] = a.groupValues[2].take(80) }
            val id = attrs["id"].orEmpty()
            val cls = attrs["class"].orEmpty().split(Regex("\\s+")).filter { it.isNotBlank() }.take(3).joinToString(".")
            val role = attrs["role"] ?: attrs["aria-label"]
            val key = buildString {
                append(tag)
                if (id.isNotBlank()) append("#").append(id)
                if (cls.isNotBlank()) append(".").append(cls)
                if (!role.isNullOrBlank()) append("[").append(role.take(40)).append("]")
            }
            if (out.size < limit) out.add(key)
        }
        return out.toList()
    }

    data class Diff(val added: List<String>, val removed: List<String>, val sameCount: Int) {
        fun describe(): String = "结构节点：新增 ${added.size}、消失 ${removed.size}、相同 $sameCount"
    }

    fun diff(before: List<String>, after: List<String>): Diff {
        val b = before.toSet(); val a = after.toSet()
        return Diff(added = after.filter { it !in b }, removed = before.filter { it !in a }, sameCount = after.count { it in b })
    }
}

/**
 * Web/UI 结构级 diff：对比两个 URL 或本地 HTML 的 DOM 结构，
 * 弥补 ui_diff 只能比像素的短板（改 class/id/aria 时像素可能没变，但结构改了）。
 */
@Singleton
class StructureDiffTool @Inject constructor(
    @ApplicationContext private val context: Context,
    private val cases: CaseStore,
    http: OkHttpClient,
) : AgentTool {

    // 2026-10-28：重定向守卫只做跳转目标解析（不再做 SSRF/私网拦截）
    private val guarded: OkHttpClient = http.newBuilder()
        .addNetworkInterceptor(RedirectGuard(allowPrivate = false))
        .build()

    override val name = "web_structure_diff"
    override val description = "对比两个网页的 DOM 结构差异。"
    override val parameters = schemaObject(
        properties = mapOf(
            "before" to prop("string", ""),
            "after" to prop("string", ""),
            "limit" to prop("integer", ""),
        ),
        required = listOf("before", "after"),
    )

    override val risk = ToolRisk.MEDIUM

    override suspend fun execute(args: JsonObject): ToolResult {
        val before = args.str("before")?.trim() ?: return ToolResult.error("缺少 before")
        val after = args.str("after")?.trim() ?: return ToolResult.error("缺少 after")
        val limit = (args["limit"]?.toString()?.toIntOrNull() ?: 4000).coerceIn(100, 20_000)
        val maxHtml = 512 * 1024
        fun load(ref: String): String? = if (ref.startsWith("http://") || ref.startsWith("https://")) {
            runCatching {
                guarded.newCall(Request.Builder().url(ref).build()).execute().use { r ->
                    if (!r.isSuccessful) error("HTTP ${r.code}")
                    val body = r.body ?: error("空响应")
                    val input = body.byteStream()
                    val buf = ByteArray(maxHtml)
                    var total = 0
                    while (total < maxHtml) {
                        val n = input.read(buf, total, maxHtml - total)
                        if (n < 0) break
                        total += n
                    }
                    String(buf, 0, total, Charsets.UTF_8)
                }
            }.getOrNull()
        } else {
            runCatching {
                val f = File(ref).takeIf { it.isFile } ?: return null
                if (f.length() > 2 * 1024 * 1024) return null
                f.readText()
            }.getOrNull()
        }
        val htmlBefore = load(before) ?: return ToolResult.error("读不到 before（文件不存在、过大，或网址打不开）：$before")
        val htmlAfter = load(after) ?: return ToolResult.error("读不到 after（文件不存在、过大，或网址打不开）：$after")
        val nodesA = HtmlStructure.nodes(htmlBefore, limit)
        val nodesB = HtmlStructure.nodes(htmlAfter, limit)
        if (nodesA.isEmpty() || nodesB.isEmpty()) {
            return ToolResult.error("结构抽取为空：可能是 SPA（JS 渲染）或非 HTML。可改用 ui_diff 比截图。")
        }
        val diff = HtmlStructure.diff(nodesA, nodesB)
        val sb = StringBuilder()
        sb.appendLine("# Web 结构 diff")
        sb.appendLine()
        sb.appendLine("- 改前：$before（${nodesA.size} 节点）")
        sb.appendLine("- 改后：$after（${nodesB.size} 节点）")
        sb.appendLine("- ${diff.describe()}")
        sb.appendLine()
        if (diff.added.isNotEmpty()) {
            sb.appendLine("## 新增节点（${diff.added.size}）")
            diff.added.take(80).forEach { sb.appendLine("- `$it`") }
            if (diff.added.size > 80) sb.appendLine("- … 其余 ${diff.added.size - 80} 条")
            sb.appendLine()
        }
        if (diff.removed.isNotEmpty()) {
            sb.appendLine("## 消失节点（${diff.removed.size}）")
            diff.removed.take(80).forEach { sb.appendLine("- `$it`") }
            if (diff.removed.size > 80) sb.appendLine("- … 其余 ${diff.removed.size - 80} 条")
        }
        if (cases.current() == null) cases.start("Web 结构对比", "dev", before)
        val saved = cases.saveRaw("web-structure-diff-" + System.currentTimeMillis() + ".md", sb.toString())
        saved?.let { cases.append(CaseEvidence(System.currentTimeMillis(), "artifact", "Web 结构 diff", diff.describe(), it.absolutePath)) }
        return ToolResult.ok(sb.toString() + "\n\n归档：${saved?.absolutePath ?: "(未保存)"}\n（像素层面的差异用 ui_diff）")
    }
}
