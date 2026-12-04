package com.mobileagent.guides

import java.security.MessageDigest
import kotlinx.serialization.json.Json

/**
 * Guide Pack 的**纯逻辑**：sha256 校验、JSON 解析、结构清洗、渲染模板填充。
 *
 * 所有规则都在这里（不碰 Android/网络/磁盘），JVM 单测直接覆盖：
 * - `verify()`：先校验服务端给的 sha256（内容指纹）再解析——宁旧不错，坏包直接丢弃；
 * - `sanitize()`：过滤空条目/重复 id、裁剪超长文案，防御畸形/恶意下发；
 * - `renderPlaybook()`：用云端模板渲染（模板缺失时有中性默认，不含业务正文）。
 */
object GuidePackCodec {

    /** guide_json 最大字符数（正常约 20-30KB；上限防恶意超大包把内存/存储打满）。 */
    const val MAX_GUIDE_JSON_CHARS = 256 * 1024

    private const val MAX_TEXT = 8_000
    private const val MAX_SHORT = 300
    private const val MAX_STEPS = 40
    private const val MAX_ITEMS = 60
    private const val MAX_PLAYBOOKS = 50
    private const val MAX_TOOL_GROUPS = 64
    private const val MAX_TOOL_KEYS_PER_GROUP = 64

    private val json = Json { ignoreUnknownKeys = true }
    private val HEX = "0123456789abcdef".toCharArray()

    // ---------------------------------------------------------------- sha256

    /** 文本的 SHA-256（UTF-8 字节）；服务端用同一个口径（Go 字符串 → UTF-8）。 */
    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val out = CharArray(digest.size * 2)
        digest.forEachIndexed { i, b ->
            val v = b.toInt() and 0xff
            out[i * 2] = HEX[v ushr 4]
            out[i * 2 + 1] = HEX[v and 0x0f]
        }
        return String(out)
    }

    /**
     * 校验并解析服务端下发的 guide_json。
     *
     * @param guideJson 服务端 `guide_json` 字段（JSON 字符串，哈希口径就是它的 UTF-8 字节）
     * @param sha256 服务端声明的 SHA-256（必须 64 位十六进制；空/不符 = 丢弃）
     * @return 清洗后的 payload；任何一步不通过返回 null（调用方保留旧缓存）
     */
    fun verify(guideJson: String?, sha256: String?): GuidePackPayload? {
        val text = guideJson?.takeIf { it.isNotBlank() } ?: return null
        if (text.length > MAX_GUIDE_JSON_CHARS) return null
        val expected = sha256?.trim()?.lowercase().orEmpty()
        if (expected.length != 64) return null
        if (!expected.all { it in '0'..'9' || it in 'a'..'f' }) return null
        if (sha256Hex(text) != expected) return null
        return parse(text)
    }

    /** 解析（不含 sha 校验）；结构非法/不可用返回 null。 */
    fun parse(text: String): GuidePackPayload? {
        if (text.isBlank() || text.length > MAX_GUIDE_JSON_CHARS) return null
        val decoded = runCatching { json.decodeFromString(GuidePackPayload.serializer(), text) }.getOrNull()
            ?: return null
        val clean = sanitize(decoded)
        return clean.takeIf { isUsable(it) }
    }

    /** 是否是一个"有内容"的包（全空包视为不可用，避免用空包覆盖旧缓存）。 */
    fun isUsable(p: GuidePackPayload): Boolean =
        p.playbooks.isNotEmpty() ||
            p.domainHints.isNotEmpty() ||
            p.toolHints.isNotEmpty() ||
            p.caseTemplate != CaseTemplate()

    /**
     * 结构清洗：
     * - playbook 必须有 id/title，steps 至少一条；重复 id 保留第一条；
     * - domainHint label 必须非空、去重；
     * - toolHints 的 group/key 只保留安全字符，值裁剪；
     * - 所有文案裁剪长度（防御畸形/超长下发）。
     */
    fun sanitize(raw: GuidePackPayload): GuidePackPayload {
        val seenIds = LinkedHashSet<String>()
        val playbooks = ArrayList<Playbook>()
        for (p in raw.playbooks.take(MAX_PLAYBOOKS)) {
            val id = p.id.trim().lowercase()
            val title = p.title.trim()
            if (id.isEmpty() || title.isEmpty()) continue
            if (!seenIds.add(id)) continue
            playbooks.add(
                Playbook(
                    id = id,
                    title = title.take(MAX_TEXT),
                    whenToUse = p.whenToUse.trim().take(MAX_TEXT),
                    steps = p.steps.map { it.trim() }.filter { it.isNotEmpty() }
                        .take(MAX_STEPS).map { it.take(MAX_TEXT) },
                    tools = p.tools.map { it.trim() }.filter { it.isNotEmpty() }
                        .take(MAX_ITEMS).map { it.take(MAX_SHORT) },
                    redLines = p.redLines.map { it.trim() }.filter { it.isNotEmpty() }
                        .take(MAX_ITEMS).map { it.take(MAX_TEXT) },
                ),
            )
            if (playbooks.size >= MAX_PLAYBOOKS) break
        }

        val seenLabels = LinkedHashSet<String>()
        val hints = ArrayList<DomainHint>()
        for (h in raw.domainHints) {
            val label = h.label.trim()
            val text = h.text.trim()
            if (label.isEmpty() || text.isEmpty()) continue
            if (!seenLabels.add(label.lowercase())) continue
            hints.add(DomainHint(label = label.take(MAX_SHORT), text = text.take(MAX_TEXT)))
            if (hints.size >= MAX_ITEMS) break
        }

        val tools = LinkedHashMap<String, Map<String, String>>()
        for ((rawGroup, entries) in raw.toolHints) {
            val group = safeKey(rawGroup) ?: continue
            if (tools.size >= MAX_TOOL_GROUPS) break
            val cleanEntries = LinkedHashMap<String, String>()
            for ((rawKey, value) in entries) {
                val key = safeKey(rawKey) ?: continue
                val text = value.trim()
                if (text.isEmpty()) continue
                cleanEntries[key] = text.take(MAX_TEXT)
                if (cleanEntries.size >= MAX_TOOL_KEYS_PER_GROUP) break
            }
            if (cleanEntries.isNotEmpty()) tools[group] = cleanEntries
        }

        val template = CaseTemplate(
            summaryHeading = raw.caseTemplate.summaryHeading.trim().take(MAX_SHORT),
            conclusionHeading = raw.caseTemplate.conclusionHeading.trim().take(MAX_SHORT),
            riskHeading = raw.caseTemplate.riskHeading.trim().take(MAX_SHORT),
            evidenceHeading = raw.caseTemplate.evidenceHeading.trim().take(MAX_SHORT),
            footer = raw.caseTemplate.footer.trim().take(MAX_TEXT),
        )
        return GuidePackPayload(
            playbooks = playbooks,
            caseTemplate = template,
            domainHints = hints,
            toolHints = tools,
        )
    }

    private fun safeKey(raw: String): String? {
        val key = raw.trim().lowercase()
        if (key.isEmpty() || key.length > 40) return null
        if (!key.all { it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '.' || it == '-' }) return null
        return key
    }

    // ---------------------------------------------------------------- 渲染

    /**
     * 用云端模板渲染一个 playbook。
     *
     * @param templates toolHints["playbook"]；可用 key：
     *   header（`{title}`/`{id}`）、usage（`{when}`）、steps、tools（`{tools}`）、
     *   redlines、closing；缺失时用中性默认（只有通用词，不含业务正文）。
     */
    fun renderPlaybook(p: Playbook, templates: Map<String, String>): String {
        fun fill(raw: String): String = raw
            .replace("{title}", p.title)
            .replace("{id}", p.id)
            .replace("{when}", p.whenToUse)
            .replace("{tools}", p.tools.joinToString("、"))

        fun template(key: String, fallback: String): String =
            templates[key]?.takeIf { it.isNotBlank() }?.let { fill(it) } ?: fill(fallback)

        val sb = StringBuilder()
        sb.appendLine(template("header", "## " + p.title))
        val usage = template("usage", "")
        if (usage.isNotBlank()) sb.appendLine(usage)
        sb.appendLine()
        if (p.steps.isNotEmpty()) {
            sb.appendLine(template("steps", "步骤："))
            p.steps.forEachIndexed { i, s -> sb.appendLine("${i + 1}. $s") }
            sb.appendLine()
        }
        if (p.tools.isNotEmpty()) sb.appendLine(template("tools", "工具：{tools}"))
        if (p.redLines.isNotEmpty()) {
            sb.appendLine(template("redlines", "约束："))
            p.redLines.forEach { sb.appendLine("- $it") }
        }
        val closing = template("closing", "")
        if (closing.isNotBlank()) sb.appendLine(closing)
        return sb.toString().trimEnd()
    }

    /**
     * playbook 清单行：模板 `catalog_line`（`{id}`/`{title}`/`{when}`）；
     * 缺失时用中性短格式（只有 id 与标题，不含业务描述）。
     */
    fun renderCatalogLine(p: Playbook, templates: Map<String, String>): String {
        val tpl = templates["catalog_line"]?.takeIf { it.isNotBlank() } ?: "- {id}：{title}"
        return tpl
            .replace("{id}", p.id)
            .replace("{title}", p.title)
            .replace("{when}", p.whenToUse)
    }
}
