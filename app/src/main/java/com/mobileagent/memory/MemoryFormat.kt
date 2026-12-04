package com.mobileagent.memory

/**
 * 长期记忆（MEMORY.md）的纯逻辑：注入预算裁剪 + 追加格式。
 *
 * 形态参考 Eta/OpenClaw 的 MEMORY.md：一个**用户可编辑的 markdown 文件**，
 * 核心内容按预算注入系统提示词，超出部分让模型用 read_file 按需读取。
 * 为什么不做成数据库：用户要能直接看、直接改、直接删——文件就是最透明的形态。
 */
object MemoryFormat {

    const val HEADER = "# KAI 长期记忆\n\n> 用户可编辑。 KAI 用 memory_write 追加；超预算时只注入前面部分，其余用 read_file 读取。\n"

    /** 单条记忆最长字符数（防止一条把预算吃满）。 */
    const val MAX_ENTRY_CHARS = 2_000

    /** 超过预算时截断到最后一个换行，避免把一句话从中间切断。 */
    fun renderForPrompt(raw: String?, maxChars: Int = 6_000): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        if (text.length <= maxChars) return text
        val cut = text.take(maxChars)
        val lastBreak = cut.lastIndexOf('\n')
        val head = if (lastBreak > maxChars / 2) cut.substring(0, lastBreak) else cut
        return head.trimEnd() + "\n\n…（长期记忆超出注入预算，其余内容请用 read_file 读取完整文件）"
    }

    /** 追加一条记忆（带日期），已存在相同内容则跳过（不看日期，避免同一天记两遍/隔天重复）；返回新内容。 */
    fun appendEntry(existing: String?, entry: String, date: String): String {
        val clean = entry.trim().replace(Regex("\\s+"), " ").take(MAX_ENTRY_CHARS)
        val base = existing?.takeIf { it.isNotBlank() } ?: HEADER
        if (clean.isEmpty()) return base
        val duplicate = base.lineSequence().any { line ->
            val t = line.trim()
            t.startsWith("- ") && t.substringAfter('：', "").trim() == clean
        }
        if (duplicate) return base
        val bullet = "- $date：$clean"
        return buildString {
            append(base.trimEnd())
            append("\n")
            append(bullet)
            append("\n")
        }
    }

    /** 解析出已记的条目数（UI 展示用；不含标题/注释）。 */
    fun countEntries(raw: String?): Int = raw?.lineSequence()
        ?.count { line -> line.trimStart().startsWith("- ") }
        ?: 0

    /** 长期记忆条目正文（去掉 "- " 前缀、保留日期），供记忆中心逐条展示与删除。 */
    fun entries(raw: String?): List<String> = raw?.lineSequence()
        ?.map { it.trim() }
        ?.filter { it.startsWith("- ") }
        ?.map { it.removePrefix("- ").trim() }
        ?.filter { it.isNotEmpty() }
        ?.toList()
        .orEmpty()

    /** 删掉长期记忆里的一条（按归一化后的完整内容匹配），标题与其它条目保留。 */
    fun removeEntry(raw: String?, entry: String): String {
        val text = raw?.trimEnd().orEmpty()
        if (text.isEmpty()) return text
        val needle = comparable(entry)
        if (needle.isEmpty()) return text
        val kept = text.lineSequence().filterNot { line ->
            val t = line.trim()
            if (!t.startsWith("- ")) return@filterNot false
            comparable(t.removePrefix("- ").trim()) == needle
        }
        return kept.joinToString("\n").trimEnd() + "\n"
    }

    /** 比对用骨架：只留有意义的字（与 ExperienceFiles.sameThing 同口径），忽略标点/大小写。 */
    private fun comparable(text: String): String = text.lowercase().filter { ch ->
        ch.isDigit() ||
            ch in 'a'..'z' ||
            ch in '\u4e00'..'\u9fff' ||
            ch in '\u3400'..'\u4dbf' ||
            ch in '\u3040'..'\u30ff' ||
            ch in '\uac00'..'\ud7af'
    }

    /**
     * 自动整理（2026-11-02）：去掉长期记忆里**完全重复**的条目（归一化后相同），保留第一次出现的位置。
     * 只动 `- ` 条目行，标题、说明、用户手写的其它内容原样保留（记忆文件是用户的，不能乱改）。
     */
    fun dedupeBullets(raw: String?): String {
        val text = raw?.trimEnd().orEmpty()
        if (text.isEmpty()) return text
        val seen = HashSet<String>()
        val kept = text.lineSequence().filter { line ->
            val t = line.trim()
            if (!t.startsWith("- ")) return@filter true
            val key = comparable(t.removePrefix("- ").trim())
            if (key.isEmpty()) return@filter true
            seen.add(key)
        }
        return kept.joinToString("\n").trimEnd() + "\n"
    }

    /** 条目总数 + 字符数（自动整理判断"要不要动"的阈值用）。 */
    fun stats(raw: String?): Pair<Int, Int> = countEntries(raw) to byteSize(raw)

    fun byteSize(raw: String?): Int = raw?.toByteArray(Charsets.UTF_8)?.size ?: 0
}
