package com.mobileagent.tools

import java.io.File

/**
 * **工具权限规则表**：用户自己定的"哪些不用问、哪些永不许"。
 *
 * 设计抄的是 Claude Code 的 allow/deny 规则表（这是目前最成熟的同类设计），
 * 因为本项目的核心痛点是**每次都要重新问一遍**：
 * 用户点"允许"只是这一次，下次同样的命令还得再点一次 —— 点多了人就麻木了，
 * 麻木之后真正危险那条也照点，防护等于没有。
 *
 * 三层判定，**用户规则最优先**：
 * ```
 * ① deny 命中        → 直接拒绝（连问都不问，也不允许"这次破例"）
 * ② allow 命中       → 直接放行（不再打扰）
 * ③ 都没有           → 交给 CommandRisk 判（现有三档 + 该问就问）
 * ```
 *
 * **deny 优先于 allow**：用户写了"永不允许 pm disable"，哪怕同时有 allow 也不放行。
 * 这条不能反 —— 否则加一条宽泛的 allow 会悄悄打开危险入口。
 *
 * 规则存在**用户能看能改的文件**里（与 skills/ 同一思路：目录即真相）：
 * `files/permissions.txt`，一行一条，`#` 开头是注释。
 */
object PermissionRules {

    /** 规则动作。 */
    enum class Action { ALLOW, DENY, ASK }

    /**
     * 一条规则。
     *
     * @param action 允许 / 拒绝 / 强制询问
     * @param tool   工具名（`*` = 所有工具）；大小写不敏感
     * @param pattern 匹配参数的模式：
     *   - 命令类工具：按"命令前缀"匹配，`pm list *` 匹配 `pm list packages`
     *   - 下载类工具：`domain:github.com` 匹配该域名
     *   - `*` = 该工具的全部调用
     */
    data class Rule(val action: Action, val tool: String, val pattern: String, val raw: String)

    data class Decision(val action: Action, val rule: Rule?)

    /** 解析结果：规则 + 无法解析的行（要告诉用户，别静默丢掉）。 */
    data class Parsed(val rules: List<Rule>, val badLines: List<String>)

    /**
     * 解析规则文件内容。
     *
     * 语法（一行一条，宽容解析——写错了不能崩，也不能静默忽略）：
     * ```
     * allow  run_shell    ls *
     * deny   run_shell    pm disable *
     * allow  download_file  domain:github.com
     * ask    run_shell    rm *
     * ```
     * 工具名与模式之间用**空白**分隔；模式本身可以含空格（命令前缀本来就带空格）。
     */
    fun parse(text: String): Parsed {
        val rules = ArrayList<Rule>()
        val bad = ArrayList<String>()
        text.lineSequence().forEachIndexed { index, rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            val parts = line.split(Regex("\\s+"), limit = 3)
            if (parts.size < 3) {
                bad.add("第 " + (index + 1) + " 行（格式应为：allow/deny/ask 工具 模式）：" + line)
                return@forEachIndexed
            }
            val action = when (parts[0].lowercase()) {
                "allow", "允许" -> Action.ALLOW
                "deny", "拒绝", "禁止" -> Action.DENY
                "ask", "询问" -> Action.ASK
                else -> {
                    bad.add("第 " + (index + 1) + " 行（动作只能是 allow/deny/ask）：" + line)
                    return@forEachIndexed
                }
            }
            rules.add(Rule(action, parts[1].lowercase(), parts[2].trim(), line))
        }
        return Parsed(rules, bad)
    }

    /**
     * 判定一次调用。
     *
     * @param toolName 工具名
     * @param argument 用来匹配的字符串：命令类传命令，下载类传 url
     * @return 命中的动作；没有规则命中返回 ASK（交给风险表）
     */
    fun decide(rules: List<Rule>, toolName: String, argument: String): Decision {
        // ★ deny 一定优先：先扫一遍所有 deny，再看 allow。
        // 反过来会让"加一条宽泛的 allow"悄悄打开危险入口。
        rules.firstOrNull { it.action == Action.DENY && matches(it, toolName, argument) }
            ?.let { return Decision(Action.DENY, it) }
        rules.firstOrNull { it.action == Action.ASK && matches(it, toolName, argument) }
            ?.let { return Decision(Action.ASK, it) }
        rules.firstOrNull { it.action == Action.ALLOW && matches(it, toolName, argument) }
            ?.let { return Decision(Action.ALLOW, it) }
        return Decision(Action.ASK, null)
    }

    private fun matches(rule: Rule, toolName: String, argument: String): Boolean {
        if (rule.tool != "*" && !rule.tool.equals(toolName, ignoreCase = true)) return false
        val p = rule.pattern
        if (p == "*") return true
        val arg = argument.trim()
        // domain: 前缀 → 匹配 URL 的域名（下载/联网类工具用）
        if (p.startsWith("domain:", ignoreCase = true)) {
            val want = p.substringAfter(':').trim().lowercase()
            val host = runCatching { java.net.URI(arg).host?.lowercase() }.getOrNull() ?: return false
            if (host.isNullOrEmpty()) return false
            // 支持 *.example.com 与精确匹配；不做后缀宽松匹配（evil-github.com 不能匹配 github.com）
            // `*.example.com` 同时覆盖裸 example.com 与子域 —— 用户写这条想表达的就是
            // "这个站及其子域"，把主站排除在外反而会让他以为规则没生效。
            return if (want.startsWith("*.")) {
                val base = want.substring(2)
                host == base || host.endsWith("." + base)
            } else {
                host == want
            }
        }
        // 通配：把 * 当"任意"，其余按前缀/包含匹配（命令前缀最常用）
        // ⚠️ 词边界不能省（真 bug）：`pm list *` 若不查边界，会放行 `pm listx` ——
        // 用户以为只放行了"列清单"，实际放行了一个名字相近的任意命令。
        if (p.endsWith("*")) {
            val head = p.dropLast(1).trim()
            if (head.isEmpty()) return true
            if (arg == head) return true
            return arg.startsWith(head) && arg[head.length].isWhitespace()
        }
        return arg == p || arg.startsWith(p + " ")
    }

    /** 给一条规则生成"以后这类不再问"的**建议模式**（弹窗上那个按钮用）。 */
    fun suggestPattern(toolName: String, argument: String): String {
        val arg = argument.trim()
        // 命令：取前两个词当前缀（`pm list` / `ls -la`），太短的取全部
        if (toolName == "run_shell") {
            // 2026-11-17 解释器感知：命令（或链中任一段）以解释器开头时，用户被问的
            // 理由是"跑了解释器"，他心智里的"这一类"就是"用 python3 跑脚本"这类执行行为；
            // 旧的"前两个词"逻辑对 `cd 目录 && python3 - <<'EOF'…` 会得出 `cd /sdcard *`，
            // 换个目录、换种拼接就失效，等于没记住（真机一个任务连问 4 次的根因）。
            com.mobileagent.tools.shell.CommandRisk.interpreterHead(arg)?.let { return "$it *" }
            // 2026-11-17 链式取实质段：`cd 目录 && sed -i …` 这类链，第一段几乎总是 cd——
            // 用它生成的规则（`cd /storage *`）只放行了导航段，链里的实质命令（sed 写入）
            // 每条照问。跳过纯 cd 段，取第一个实质段的**命令名**生成"这一类"。
            // 只取命令名（`sed *`）而不取第二词：实质段的第二词常是引号被抹后的文件参数
            //（`sed 's/a/b/' f > g` → `sed f *` 只放行首参数叫 f 的，等于没记住）；
            // 命令名粒度与解释器/删除类一致（python3 * / rm *），是用户点"记住"时的心智。
            if (com.mobileagent.tools.shell.CommandRisk.hasChaining(arg)) {
                val substantive = com.mobileagent.tools.shell.CommandRisk.chainSegments(arg)
                    .firstOrNull { it != "cd" && !it.startsWith("cd ") }
                if (substantive != null) {
                    substantive.split(Regex("\\s+")).firstOrNull { it.isNotBlank() && !it.startsWith("-") }
                        ?.let { return "$it *" }
                }
            }
            return wordsPattern(arg)
        }
        // 下载/联网：按域名放行
        val host = runCatching { java.net.URI(arg).host }.getOrNull()
        if (!host.isNullOrBlank()) return "domain:" + host
        return "*"
    }

    /**
     * 取一段命令的前两个**非选项词**作为"这一类"：
     * - `pm list packages` → `pm list *`（好：只放行"列清单"）
     * - 若只取命令名 → `pm *`，会把 `pm disable` 一起放行 —— 那正是出过事故的命令
     * - **遇到第一个选项就停止收集**：选项之后的都是参数，不构成"这一类"。
     *   - `pm list packages -3` → 收 pm / list，遇到 -3 停 → `pm list *`
     *   - `ls -la /sdcard`     → 收 ls，遇到 -la 停      → `ls *`
     */
    private fun wordsPattern(cmd: String): String {
        val words = cmd.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return "*"
        val meaningful = ArrayList<String>(2)
        for (w in words) {
            if (w.startsWith("-")) break
            meaningful.add(w)
            if (meaningful.size == 2) break
        }
        if (meaningful.isEmpty()) return "*"
        return meaningful.joinToString(" ") + " *"
    }

    // ---------- 读写 ----------

    fun file(context: android.content.Context): File = File(context.filesDir, "permissions.txt")

    /** 读规则（文件不存在就返回空表；读不出来也不抛错）。 */
    fun load(context: android.content.Context): Parsed =
        runCatching {
            val f = file(context)
            if (!f.isFile) Parsed(emptyList(), emptyList()) else parse(f.readText())
        }.getOrDefault(Parsed(emptyList(), emptyList()))

    /** 追加一条规则（幂等：已存在的完全相同规则不再重复写）。 */
    fun append(context: android.content.Context, line: String): Boolean = runCatching {
        val f = file(context)
        val existing = if (f.isFile) f.readText() else ""
        if (existing.lineSequence().any { it.trim() == line.trim() }) return false
        val header = if (existing.isBlank()) DEFAULT_HEADER else ""
        f.appendText((if (existing.isBlank() || existing.endsWith("\n")) "" else "\n") + header + line + "\n")
        true
    }.getOrDefault(false)

    /**
     * 已记住的规则原文（非注释行，保持文件顺序）——供「权限与审批」页列出/撤销。
     * 2026-11-16 之前「允许并记住」写入后没有任何界面能看到/删掉它们（体验审计 P0-2）。
     */
    fun rememberedLines(context: android.content.Context): List<String> = runCatching {
        val f = file(context)
        if (!f.isFile) return emptyList()
        f.readText().lineSequence().map { it.trimEnd() }
            .filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
            .toList()
    }.getOrDefault(emptyList())

    /** 删除一条已记住的规则（按原文精确匹配；保留注释与其余行）。返回是否真的删了。 */
    fun removeLine(context: android.content.Context, line: String): Boolean = runCatching {
        val f = file(context)
        if (!f.isFile) return false
        val lines = f.readText().lines()
        val idx = lines.indexOfFirst { it.trim() == line.trim() }
        if (idx < 0) return false
        val kept = lines.filterIndexed { i, _ -> i != idx }.joinToString("\n")
        f.writeText(if (kept.isEmpty()) "" else kept + "\n")
        true
    }.getOrDefault(false)

    val DEFAULT_HEADER = """
        # 工具权限规则（一行一条，# 开头是注释）
        #
        #   allow  工具  模式    这一类直接放行，不再问你
        #   deny   工具  模式    这一类永远不允许（比 allow 优先）
        #   ask    工具  模式    这一类每次都问（哪怕风险表认为安全）
        #
        # 工具名写 * 表示所有工具；模式里写 * 表示任意。
        # 命令类按前缀匹配：allow run_shell pm list *   → 放行所有 pm list ... 
        # 下载类按域名匹配：allow download_file domain:github.com
        #
        # 这个文件你可以直接改；改完回 App 生效（不用重装）。

    """.trimIndent() + "\n"
}
