package com.mobileagent.memory

import android.content.Context
import com.mobileagent.experience.Experience
import com.mobileagent.experience.ExperienceStore

/**
 * 记忆中心：把三处记忆**合并成一个可检索的视图**（2026-11-12）。
 *
 * 现状（改造前）是三套存储、三条注入路径：
 *  - `experience/preferences.md`（偏好）
 *  - `experience/corrections.md`（纠正）
 *  - `memory/MEMORY.md`（长期记忆，用户可编辑）
 *
 * 问题不是"存得不对"，而是**用的时候各走各的**：
 *  - 界面里分成三块，用户想找"我是不是记过这个"要找三遍；
 *  - 注入时三条路径各读各的，同一条内容写两处就会重复占上下文；
 *  - 记忆越攒越多时只能整体截断（`MEMORY.md` 超过 6000 字就只注前面），
 *    跟当前任务无关的旧条目照样进 prompt，真正相关的却可能被截掉。
 *
 * 这次做两件事，**不动存储格式**（用户手改的文件继续有效，也不做数据迁移）：
 *  1. 合并：三处读成一个列表，跨来源去重，每条带来源标签；
 *  2. 检索：按本轮任务文本给每条打分，只把**相关 + 少量最近**的条目放进预算，
 *     而不是"按文件顺序截断"。
 *
 * 纯逻辑（[readEntries] 之外）不碰 Android，便于单测；[read] 只做 IO 收口。
 */
object MemoryHub {

    const val SOURCE_PREFERENCE = "preference"
    const val SOURCE_CORRECTION = "correction"
    const val SOURCE_LONGTERM = "longterm"

    /** 注入预算（字符）：与改造前 `LongTermMemory.injectable` 的默认预算一致。 */
    const val DEFAULT_BUDGET_CHARS = 6_000

    /** 即使跟任务完全不相关，也至少保留这么多条最近记忆（偏好/纠正通常是"always on"）。 */
    const val ALWAYS_KEEP = 6

    data class Entry(
        val source: String,
        val text: String,
        /** 长期记忆条目里的日期前缀（`2026-11-11：`）；其它来源为 null。 */
        val date: String? = null,
    ) {
        val id: String get() = source + "|" + text
        val label: String
            get() = when (source) {
                SOURCE_PREFERENCE -> "偏好"
                SOURCE_CORRECTION -> "纠正"
                else -> "长期"
            }
    }

    // ---------------------------------------------------------------- 读取 / 合并

    /** 从三处存储读成统一列表（顺序：纠正 → 偏好 → 长期；跨来源去重）。 */
    fun read(context: Context, experienceStore: ExperienceStore): List<Entry> {
        val recalled = runCatching { experienceStore.recall() }.getOrDefault(Experience())
        val longTermRaw = runCatching { LongTermMemory.read(context) }.getOrDefault("")
        return merge(recalled, longTermRaw)
    }

    /**
     * 纯合并逻辑：三处列表 → 去重后的统一列表。
     *
     * 去重口径用 [MemoryFormat] / [ExperienceStore.ExperienceFiles] 同款"只留有意义的字"，
     * 所以"回答用中文！"和"回答用中文"被视为同一条；重复时保留优先级更高的来源
     * （纠正 > 偏好 > 长期）——纠正信息量最大，优先保留。
     */
    fun merge(experience: Experience, longTermRaw: String?): List<Entry> {
        val out = ArrayList<Entry>()
        val seen = HashSet<String>()

        fun add(source: String, text: String, date: String? = null) {
            val clean = text.trim()
            if (clean.isEmpty()) return
            val key = comparable(stripDate(clean))
            if (key.isEmpty() || !seen.add(key)) return
            out.add(Entry(source, clean, date))
        }

        experience.corrections.forEach { add(SOURCE_CORRECTION, it) }
        experience.preferences.forEach { add(SOURCE_PREFERENCE, it) }
        MemoryFormat.entries(longTermRaw).forEach { raw ->
            val date = DATE_PREFIX.find(raw)?.groupValues?.get(1)
            add(SOURCE_LONGTERM, raw, date)
        }
        return out
    }

    // ---------------------------------------------------------------- 检索

    /**
     * 按任务文本检索。
     *
     * @param taskText 用户本轮原话（上下文压缩后的也算，反正只是关键词来源）
     * @param budgetChars 注入预算（字符）
     * @return 选中的条目（保持"相关优先、最近次之"的顺序），总字符不超过预算
     */
    fun retrieve(
        entries: List<Entry>,
        taskText: String,
        budgetChars: Int = DEFAULT_BUDGET_CHARS,
    ): List<Entry> {
        if (entries.isEmpty()) return emptyList()
        val budget = budgetChars.coerceAtLeast(200)
        val tokens = tokensOf(taskText)

        val scored = entries.mapIndexed { index, entry ->
            Triple(entry, score(entry.text, tokens), index)
        }
        // 相关度高的先放；同分时越靠后（越新）越优先
        val ordered = scored.sortedWith(
            compareByDescending<Triple<Entry, Int, Int>> { it.second }
                .thenByDescending { it.third },
        )

        val picked = ArrayList<Entry>()
        var used = 0
        // 1) 先按相关度装，直到预算用完
        for ((entry, _, _) in ordered) {
            val cost = entry.text.length + 8
            if (used + cost > budget) continue
            picked.add(entry)
            used += cost
        }
        // 2) 相关条目不足 ALWAYS_KEEP 时，用最近的补齐（偏好类需要常驻）
        if (picked.size < ALWAYS_KEEP) {
            val remaining = entries.filter { it !in picked }.takeLast(ALWAYS_KEEP - picked.size)
            for (entry in remaining) {
                val cost = entry.text.length + 8
                if (used + cost > budget) break
                picked.add(entry)
                used += cost
            }
        }
        // 按"相关度从高到低"输出：模型对开头的内容注意力最强，
        // 所以最相关的记忆必须排在最前面（之前按文件顺序输出，等于把真正相关的那条压在最后）。
        return picked
    }

    /**
     * 打分（整数，越大越相关）。
     *
     * 只用可解释的规则，不上 embedding：
     * - 条目文本里出现任务中的"词"（中文 2 字片段 / 英文单词）→ +权重；
     * - 出现得越多越相关；
     * - 极短条目（"用中文"）不因为短就被判无关——命中一次就算强信号。
     */
    fun score(text: String, tokens: Set<String>): Int {
        if (tokens.isEmpty()) return 0
        val hay = text.lowercase()
        var hits = 0
        for (token in tokens) {
            if (hay.contains(token)) hits++
        }
        if (hits == 0) return 0
        // 命中比例 + 绝对命中数：长条目命中 2 个词，不该比短条目命中 1 个词差太多
        return hits * 10 + (hits * 100 / (tokens.size.coerceAtLeast(1)))
    }

    /** 任务文本 → 检索词（中文按 2 字滑窗，英文/数字按词）。过短的任务不产生词。 */
    fun tokensOf(taskText: String): Set<String> {
        val text = taskText.trim().lowercase()
        if (text.length < 4) return emptySet()
        val out = HashSet<String>()
        // 英文/数字单词
        Regex("[a-z0-9_]{3,}").findAll(text).forEach { out.add(it.value) }
        // 中文/日文/韩文：连续段取 2 字滑窗（"下载文件" → 下载/载文/文件）
        Regex("[\\u4e00-\\u9fff\\u3040-\\u30ff\\uac00-\\ud7af]{2,}").findAll(text).forEach { m ->
            val seg = m.value
            for (i in 0 until seg.length - 1) out.add(seg.substring(i, i + 2))
        }
        return out
    }

    // ---------------------------------------------------------------- 还原成注入格式

    /** 选中的条目 → `Experience`（沿用现有提示词段落格式，避免改动 SystemPrompt 契约）。 */
    fun asExperience(picked: List<Entry>): Experience = Experience(
        preferences = picked.filter { it.source == SOURCE_PREFERENCE }.map { it.text },
        corrections = picked.filter { it.source == SOURCE_CORRECTION }.map { it.text },
    )

    /** 选中的长期记忆 → MEMORY.md 形态的文本（带标题，供现有段落渲染）。 */
    fun asLongTermText(picked: List<Entry>): String? {
        val items = picked.filter { it.source == SOURCE_LONGTERM }
        if (items.isEmpty()) return null
        return buildString {
            appendLine(MemoryFormat.HEADER.trimEnd())
            appendLine()
            items.forEach { entry ->
                appendLine("- " + entry.text)
            }
        }.trimEnd()
    }

    // ---------------------------------------------------------------- UI 搜索

    /** 界面搜索：空查询返回全部；否则按相关度排序。 */
    fun search(entries: List<Entry>, query: String): List<Entry> {
        val q = query.trim()
        if (q.isEmpty()) return entries
        val tokens = tokensOf(q).ifEmpty { setOf(q.lowercase()) }
        return entries
            .map { it to score(it.text, tokens) }
            .filter { it.second > 0 || it.first.text.contains(q, ignoreCase = true) }
            .sortedByDescending { it.second }
            .map { it.first }
    }

    // ---------------------------------------------------------------- 内部

    private val DATE_PREFIX = Regex("^(\\d{4}-\\d{2}-\\d{2})[：:]\\s*")

    private fun stripDate(text: String): String = DATE_PREFIX.replace(text, "")

    /** 与 ExperienceFiles.sameThing / MemoryFormat 同口径：只留有意义的字。 */
    private fun comparable(text: String): String = text.lowercase().filter { ch ->
        ch.isDigit() ||
            ch in 'a'..'z' ||
            ch in '\u4e00'..'\u9fff' ||
            ch in '\u3400'..'\u4dbf' ||
            ch in '\u3040'..'\u30ff' ||
            ch in '\uac00'..'\ud7af'
    }
}
