package com.mobileagent.agent

/**
 * 输入框里 `/技能` 命令的解析与重写（单一口径，给 UI 多选器与后端注入共用）。
 *
 * 2026-11-20 用户要求：输入框 "+" → "技能" 改成**圆圈多选**，并且第二次打开时
 * **追加**而不是覆盖前面已选的技能（`/技能A /技能B` 一次调用多个）。
 *
 * 这里把"命令区"与"正文"切开：命令区 = 开头连续由空白分隔、每个都以 `/` 开头的 token
 * （token 内可用逗号/顿号/分号再分多个名字）；第一个不以 `/` 开头的 token 起就是正文。
 */
internal object SkillInvocation {

    /** 解析结果：命令区里的技能名 + 去掉命令区后的正文。 */
    data class Parsed(val names: List<String>, val rest: String)

    /** 解析结果：技能名（去重、去空、去掉可选 `/` 前缀；2026-11-20 用户拍板不限制个数）。 */
    fun parseNames(text: String?): List<String> = parse(text).names

    /** 完整解析：技能名列表 + 正文（正文用于回填输入框，不能丢）。 */
    fun parse(text: String?): Parsed {
        val raw = text?.trimStart().orEmpty()
        if (raw.isEmpty()) return Parsed(emptyList(), "")
        if (!raw.startsWith("/")) return Parsed(emptyList(), raw)

        val out = LinkedHashSet<String>()
        var consumedEnd = 0
        var commandEnded = false
        for (match in Regex("\\S+").findAll(raw)) {
            val token = match.value
            // 命令区跨行即结束：第二行起都算正文
            if (raw.substring(0, match.range.first).contains('\n')) {
                commandEnded = true
                break
            }
            if (!token.startsWith("/")) {
                commandEnded = true
                break
            }
            val body = token.removePrefix("/")
            if (body.isEmpty()) return Parsed(emptyList(), raw) // 只打了个 "/"
            body.split(Regex("[,，、;；]"))
                .map { decodeName(it.trim().removePrefix("/").trim()) }
                .filter { it.isNotEmpty() }
                .forEach { out.add(it) }
            consumedEnd = match.range.last + 1
        }
        if (!commandEnded && out.isEmpty()) return Parsed(emptyList(), raw)
        val rest = raw.substring(consumedEnd.coerceAtMost(raw.length)).trimStart()
        return Parsed(out.toList(), rest)
    }

    /** 把技能选择写回输入框：只重写开头命令区，正文原样保留（不限个数）。 */
    fun applySelection(text: String?, selected: List<String>): String {
        val rest = parse(text).let { parsed ->
            // 没命中命令区（比如用户还没写 /）：原样当正文
            if (parsed.names.isEmpty() && !text.orEmpty().trimStart().startsWith("/")) text.orEmpty().trimStart()
            else parsed.rest
        }
        val names = selected
            .map { it.trim().removePrefix("/").trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (names.isEmpty()) return rest
        val prefix = names.joinToString(" ") { "/" + encodeName(it) }
        return if (rest.isEmpty()) "$prefix " else "$prefix $rest"
    }

    /**
     * 技能名里可能有空格（如 "APK 静态侦查"），而命令区用空格分隔多个技能：
     * 写进输入框时把空格编码成 %20，解析时再还原，避免被拆成两个 token。
     */
    fun encodeName(name: String): String = name.trim().replace(" ", "%20")

    fun decodeName(name: String): String = name.replace("%20", " ").replace("%2B", "+")

    /** 多选器点一下：已选则取消，未选则追加到末尾（不限个数）。 */
    fun toggle(current: List<String>, name: String): List<String> {
        val target = name.trim().removePrefix("/").trim()
        if (target.isEmpty()) return current
        if (current.any { it.equals(target, ignoreCase = true) }) {
            return current.filterNot { it.equals(target, ignoreCase = true) }
        }
        return current + target
    }
}
