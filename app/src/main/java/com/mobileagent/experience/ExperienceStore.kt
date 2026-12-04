package com.mobileagent.experience

import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** 记忆的召回结果：注入系统提示词的那一小段。 */
data class Experience(
    /** 用户偏好（用户本人说过、或模型按纪律记下的），用「一句话一条」存 */
    val preferences: List<String> = emptyList(),
    /** 最近的纠正记录（时间倒序）：被纠正过的事不要再犯 */
    val corrections: List<String> = emptyList(),
) {
    val isEmpty: Boolean get() = preferences.isEmpty() && corrections.isEmpty()

    /** 拼成注入提示词的文本；两部分都为空时返回 null（不注入空节，省 token）。 */
    fun render(): String? {
        if (isEmpty) return null
        val sb = StringBuilder()
        if (preferences.isNotEmpty()) {
            sb.appendLine("## 用户偏好（用过之后攒下来的，按这个来）")
            preferences.forEach { sb.appendLine("- " + it) }
        }
        if (corrections.isNotEmpty()) {
            if (sb.isNotEmpty()) sb.appendLine()
            sb.appendLine("## 被纠正过的（别再犯第二次）")
            corrections.forEach { sb.appendLine("- " + it) }
        }
        return sb.toString().trimEnd()
    }
}

/**
 * 「越用越强」的落地：把纠正、偏好、踩过的坑存下来，下次任务开始自动带进上下文。
 *
 * 为什么要这一层（而不是继续往系统提示词里堆规则）：
 * 规则是死的——它只覆盖写规则时想到的情况，没覆盖到的地方就退化。而"这个用户在这类事上要什么"
 * 是活的：用过一次就知道，下次不用再推理、也不用再问。
 *
 * 存储（App 私有目录，跟着应用走，不依赖共享存储权限）：
 *
 *     files/experience/preferences.md   用户偏好，一句话一条（有上限，满了丢最旧的）
 *     files/experience/corrections.md   纠正记录，时间倒序一行一条
 *
 * 两条硬约束，都是为了不把上下文撑大：
 * 1. **有上限**：偏好 [MAX_PREFERENCES] 条、纠正 [MAX_CORRECTIONS] 条，超了从最旧的开始丢；
 * 2. **去重**：同一件事记两遍没有意义，反而稀释注意力。
 *
 * 另一个刻意的设计：**目录由外部给**（Hilt 从 filesDir 拼，单测给临时目录）。
 * 这样"满了怎么丢、重复怎么判、读不出来怎么办"这些边界全都能在普通 JVM 单测里跑，
 * 不用真机、也不用 mock 框架。
 */
@Singleton
class ExperienceStore @Inject constructor(
    @ExperienceDir private val directory: File,
) {

    private fun dir(): File = directory.also { runCatching { it.mkdirs() } }

    private fun prefsFile(): File = File(dir(), PREFERENCES)

    private fun correctionsFile(): File = File(dir(), CORRECTIONS)

    /** 供界面展示：偏好文件所在位置（用户可以自己看/改/删）。 */
    fun folderPath(): String = dir().absolutePath

    /** 读回注入用的记忆。任何 IO 异常都当作"没有记忆"，绝不因为记忆读不出来挡住任务。 */
    fun recall(): Experience {
        val preferences = runCatching {
            ExperienceFiles.parseItems(prefsFile().readText())
        }.getOrDefault(emptyList()).takeLast(MAX_PREFERENCES)
        val corrections = runCatching {
            ExperienceFiles.parseItems(correctionsFile().readText())
        }.getOrDefault(emptyList()).take(MAX_CORRECTIONS)
        return cap(Experience(preferences, corrections))
    }

    /**
     * 记一条用户偏好。重复的（归一化后相同）不重复写。
     * @return true = 真的是新内容（调用方可以据此告诉用户"记住了"）
     */
    fun addPreference(text: String): Boolean {
        val clean = ExperienceFiles.normalize(text) ?: return false
        val current = runCatching { ExperienceFiles.parseItems(prefsFile().readText()) }.getOrDefault(emptyList())
        if (current.any { ExperienceFiles.sameThing(it, clean) }) return false
        // 2026-11-02 记忆整理：新偏好会"吞掉"被它包含的旧条目（如"回答用中文" → "回答用中文，先给结论"），
        // 避免记忆越记越乱、同一件事留好几条。
        val next = (current.filterNot { ExperienceFiles.isRedundant(it, clean) } + clean)
            .takeLast(MAX_PREFERENCES)
        return runCatching {
            prefsFile().writeText(ExperienceFiles.renderItems(next))
            true
        }.getOrDefault(false)
    }

    /**
     * 记一条纠正（用户在某个判断上纠正了 Agent）。最新的排最前。
     * @return true = 真的是新内容
     */
    fun addCorrection(text: String): Boolean {
        val clean = ExperienceFiles.normalize(text) ?: return false
        val current = runCatching { ExperienceFiles.parseItems(correctionsFile().readText()) }.getOrDefault(emptyList())
        if (current.any { ExperienceFiles.sameThing(it, clean) }) return false
        val next = (listOf(clean) + current).take(MAX_CORRECTIONS)
        return runCatching {
            correctionsFile().writeText(ExperienceFiles.renderItems(next))
            true
        }.getOrDefault(false)
    }

    /**
     * 删掉某一条偏好（内容完全匹配，判重规则同 [ExperienceFiles.sameThing]）。
     * @return true = 真的删掉了
     */
    fun removePreference(text: String): Boolean {
        val current = runCatching { ExperienceFiles.parseItems(prefsFile().readText()) }.getOrDefault(emptyList())
        val next = current.filterNot { ExperienceFiles.sameThing(it, text) }
        if (next.size == current.size) return false
        return runCatching {
            prefsFile().writeText(ExperienceFiles.renderItems(next))
            true
        }.getOrDefault(false)
    }

    /** 删掉某一条纠正记录。 */
    fun removeCorrection(text: String): Boolean {
        val current = runCatching { ExperienceFiles.parseItems(correctionsFile().readText()) }.getOrDefault(emptyList())
        val next = current.filterNot { ExperienceFiles.sameThing(it, text) }
        if (next.size == current.size) return false
        return runCatching {
            correctionsFile().writeText(ExperienceFiles.renderItems(next))
            true
        }.getOrDefault(false)
    }

    /** 用户清空记忆（界面上的「忘掉」按钮）。 */
    fun clear(): Boolean = runCatching {
        prefsFile().delete()
        correctionsFile().delete()
        true
    }.getOrDefault(false)

    /**
     * 整组替换偏好/纠正（自动整理写回用：先去重合并，再一次性落盘）。
     * 只在明确要"整理"的路径调用；普通写入仍走 [addPreference]/[addCorrection]（带判重与上限）。
     */
    fun replaceAll(preferences: List<String>, corrections: List<String>): Boolean = runCatching {
        val prefs = preferences.mapNotNull { ExperienceFiles.normalize(it) }.takeLast(MAX_PREFERENCES)
        val corrs = corrections.mapNotNull { ExperienceFiles.normalize(it) }.take(MAX_CORRECTIONS)
        prefsFile().writeText(ExperienceFiles.renderItems(prefs))
        correctionsFile().writeText(ExperienceFiles.renderItems(corrs))
        true
    }.getOrDefault(false)

    /** 总字符数超上限时，优先丢偏好里最旧的（纠正记录更值钱，最后才动）。 */
    private fun cap(experience: Experience): Experience {
        if ((experience.render()?.length ?: 0) <= MAX_RECALL_CHARS) return experience
        val prefs = ArrayDeque(experience.preferences)
        var result = experience
        while ((result.render()?.length ?: 0) > MAX_RECALL_CHARS && prefs.isNotEmpty()) {
            prefs.removeFirst()
            result = result.copy(preferences = prefs.toList())
        }
        val corrections = ArrayDeque(result.corrections)
        while ((result.render()?.length ?: 0) > MAX_RECALL_CHARS && corrections.isNotEmpty()) {
            corrections.removeLast()
            result = result.copy(corrections = corrections.toList())
        }
        return result
    }

    companion object {
        private const val PREFERENCES = "preferences.md"
        private const val CORRECTIONS = "corrections.md"

        /** 偏好条数上限：够用即可，多了会挤占每次请求的上下文。 */
        const val MAX_PREFERENCES = 40

        /** 纠正记录上限（时间倒序保留最新的）。 */
        const val MAX_CORRECTIONS = 30

        /** 注入提示词的总字符上限：宁可少给几条，也不能把每次请求撑大。 */
        const val MAX_RECALL_CHARS = 2400

        /** 给单测用：直接指定记忆目录，不经过 Android。 */
        fun inDirectory(directory: File): ExperienceStore = ExperienceStore(directory)
    }
}

/**
 * 记忆文件的纯逻辑：解析 / 渲染 / 归一化 / 判重。
 *
 * 刻意不碰 Android API —— 「满了怎么丢、重复的怎么判」这些边界行为全靠它，必须能单测。
 */
object ExperienceFiles {

    /** 空白（含半角空格、制表、换行与全角空格）。 */
    private val WHITESPACE = Regex("[ \\t\\n\\r\\u3000]+")

    /** 一句话一条；跳过空行与 markdown 标题（文件是给人看也给人改的，标题不参与解析）。 */
    fun parseItems(raw: String?): List<String> = raw
        ?.lineSequence()
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() && !it.startsWith("#") }
        ?.map { it.removePrefix("-").trim() }
        ?.filter { it.isNotEmpty() }
        ?.toList()
        .orEmpty()

    fun renderItems(items: List<String>): String {
        if (items.isEmpty()) return ""
        return items.joinToString("\n") { "- " + it.trim() } + "\n"
    }

    /** 单条记忆最长字符数（2026-11-03 用户反馈：记忆条目像小作文，挤爆界面/提示词）。 */
    const val MAX_ENTRY_CHARS = 80

    /** 模型爱写的前缀，存之前剥掉（"用户要求：每次动手前…" → "每次动手前…"）。 */
    private val PREFIXES = listOf(
        "用户要求：", "用户要求:", "用户：", "用户:", "记住：", "记住:",
        "请记住：", "请记住:", "要求：", "要求:",
    )

    /** 归一化：合并空白、去掉首尾标点与前缀，并压到 [MAX_ENTRY_CHARS] 以内。空白/只有标点返回 null。 */
    fun normalize(text: String): String? {
        var collapsed = text.replace(WHITESPACE, " ")
            .trim()
            .trim('-', '*', '　', '。', '，', ',', '.', '：', ':')
        PREFIXES.forEach { prefix ->
            if (collapsed.startsWith(prefix)) collapsed = collapsed.removePrefix(prefix).trim()
        }
        collapsed = collapsed.trim('-', '*', '　', '。', '，', ',', '.', '：', ':')
        if (collapsed.isBlank()) return null
        return compact(collapsed)
    }

    /**
     * 截到上限内，尽量断在句读处（。；！，），避免把一句话从中间切断；
     * 前半段太短（<20 字）就直接截断，防止"好的。"这种被当成长记忆。
     */
    fun compact(text: String): String {
        val t = text.trim()
        if (t.length <= MAX_ENTRY_CHARS) return t
        val head = t.take(MAX_ENTRY_CHARS)
        val cut = sequenceOf('。', '；', '！', ';', '，', ',')
            .map { head.lastIndexOf(it) }
            .filter { it >= 20 }
            .maxOrNull()
        return (if (cut != null) head.take(cut) else head.trimEnd()).trim()
    }

    /** 判重：忽略大小写、空白与标点后相同即视为同一件事。 */
    fun sameThing(a: String, b: String): Boolean {
        val left = comparable(a)
        val right = comparable(b)
        return left.isNotEmpty() && left == right
    }

    /**
     * 新条目是否"吸收"旧条目（2026-11-02 记忆整理）。
     *
     * 归一化后一方包含另一方、且较短一方至少 4 个字 → 视为同一件事的不同说法
     * （例：旧"回答用中文" 被新"回答用中文，先给结论"吸收），写新条目时删掉旧的，避免记忆越记越乱。
     */
    fun isRedundant(old: String, new: String): Boolean {
        val a = comparable(old)
        val b = comparable(new)
        if (a.isEmpty() || b.isEmpty() || a == b) return false
        val shorter = if (a.length <= b.length) a else b
        val longer = if (a.length <= b.length) b else a
        return shorter.length >= 4 && longer.contains(shorter)
    }

    /**
     * 规则整理：合并"互相包含"的条目（保留信息更全的那条），并去掉完全重复的。
     *
     * 顺序策略：保持首次出现的相对位置，被吸收条目删除；结果仍是稳定顺序（便于用户对照）。
     * 纯函数、无 IO —— 自动整理的"规则层"完全靠它，可单测。
     */
    fun mergeRedundant(items: List<String>): List<String> {
        val result = mutableListOf<String>()
        for (raw in items) {
            val clean = normalize(raw) ?: continue
            if (result.any { sameThing(it, clean) }) continue
            // 新条目吸收旧的：旧条目被删，新条目（信息更全）放到原位置附近
            val supersedesIndex = result.indexOfFirst { isRedundant(it, clean) }
            if (supersedesIndex >= 0) {
                result.removeAt(supersedesIndex)
                result.add(supersedesIndex, clean)
                continue
            }
            // 旧条目已包含新条目：新条目是冗余，跳过
            if (result.any { isRedundant(clean, it) }) continue
            result.add(clean)
        }
        return result
    }

    /**
     * 比对用的骨架：只留"有意义的字"——字母、数字、CJK/假名/谚文，丢掉空白与标点。
     *
     * 不用 code > 0x2E80 这类阈值：那样会把中文标点也算进去，判重就失去意义；
     * 也不依赖 isLetterOrDigit()（不同 JDK 对 CJK 的归类口径不完全一致）。
     */
    private fun comparable(text: String): String = text.lowercase().filter { ch ->
        ch.isDigit() ||
            ch in 'a'..'z' ||
            ch in '\u4e00'..'\u9fff' ||
            ch in '\u3400'..'\u4dbf' ||
            ch in '\u3040'..'\u30ff' ||
            ch in '\uac00'..'\ud7af'
    }
}

