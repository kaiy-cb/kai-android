package com.mobileagent.agent

import com.mobileagent.agent.mode.ModeCapabilityPacks
import com.mobileagent.data.db.SkillEntity

/**
 * 技能路由器：任务开始时按用户输入自动选择匹配的技能，把**全文**注入本轮系统提示词。
 *
 * 为什么不能只靠提示词让模型自己 use_skill：0.1.12 的真机 A/B 已经证明，弱模型经常
 * 该用技能却不用、或用错。路由器是确定性的代码路径，命中即加载，不依赖模型自觉。
 *
 * 设计约束：
 * - 只做**多标签、有上限（默认 2 个，硬上限 3 个全文）**的选择，避免一次注入全部技能把上下文撑爆；
 * - 规则用关键词（中文/英文），技能不存在时自动跳过（技能包会随云端更新，名字可能变）；
 * - 用户显式 /技能 调用时不走路由器（由调用方跳过）。
 *
 * 2026-11-10：补齐「游戏辅助/修改器/挂机/自瞄/透视/内存/脱壳/加固/协议/抓包/反调试」等词，
 * 并把 game-reverse-workflow 排到 game-cheat-dev 之前——先按标准逆向流程分诊，再谈具体外挂实现。
 */
object SkillRouter {

    /** 一个命中结果：技能 + 为什么加载（写进提示词，模型知道依据）。 */
    data class Match(val skill: SkillEntity, val reason: String, val score: Int)

    private data class Rule(
        val keywords: List<String>,
        val skillNames: List<String>,
        val reason: String,
        val priority: Int = 0,
    )

    /** 逆向模式的"专精优先"规则：任务连关键词都对上时，具体技能排到通用技能前面。 */
    private data class DomainRule(val keywords: List<String>, val skill: String)

    private val reverseDomainRules = listOf(
        DomainRule(
            listOf("frida", "hook", "注入", "动态调试", "attach", "spawn", "native hook"),
            "frida-workflow",
        ),
        DomainRule(
            listOf("apk", "apks", "xapk", "分包", "加固", "脱壳", "分诊", "重打包", "dex"),
            "apk-triage",
        ),
        DomainRule(
            listOf("反作弊", "反调试", "过检测", "绕过检测", "完整性校验", "root 检测", "模拟器检测"),
            "anti-cheat-response",
        ),
        // 先走游戏逆向标准流程（分诊 → 引擎/保护识别 → 取证），再落到具体外挂实现。
        DomainRule(
            listOf("外挂", "游戏辅助", "辅助", "修改器", "挂机", "自瞄", "透视", "游戏脚本", "游戏安全", "内存修改", "内存读写", "内存扫描", "脚本注入", "游戏破解"),
            "game-reverse-workflow",
        ),
        DomainRule(
            listOf("外挂", "内存修改", "内存读写", "内存扫描", "游戏辅助", "修改器", "ce ", "cheat engine"),
            "game-cheat-dev",
        ),
    )

    /** 一个技能正文最多注入多少字符（3 个技能合计约 18k 字符，约 4.5k token）。 */
    const val MAX_CHARS_PER_SKILL = 6000

    /** 一次最多注入几个技能的**全文**（再多就只靠 use_skill 按需读取）。 */
    const val MAX_MATCHES = 3

    private val rules = listOf(
        Rule(
            keywords = listOf(
                "外挂", "游戏辅助", "游戏逆向", "辅助工具", "辅助脚本", "修改器", "挂机", "自瞄", "透视",
                "游戏脚本", "游戏安全", "游戏破解", "内存修改", "内存读写", "内存扫描", "内存注入", "脚本注入",
                "il2cpp", "unity", "ue4", "ue5", "unreal", "注入", "dma", "ce ", "cheat engine",
            ),
            // game-reverse-workflow 先于 game-cheat-dev：先标准分诊流程，再写具体实现。
            skillNames = listOf("game-reverse-workflow", "game-cheat-dev", "game-hacking", "android-memory", "game-engine-resources", "anti-cheat-analysis"),
            reason = "游戏/外挂/内存修改相关",
            priority = 22,
        ),
        Rule(
            keywords = listOf("反作弊", "反外挂", "反调试", "过检测", "绕过检测", "反 frida", "anti-frida", "检测绕过", "完整性校验", "root 检测", "模拟器检测", "游戏安全", "检测点"),
            skillNames = listOf("anti-cheat-response", "anti-cheat-analysis", "frida-workflow"),
            reason = "反作弊/反调试/检测绕过相关",
            priority = 20,
        ),
        Rule(
            keywords = listOf(
                "逆向", "逆向工程", "反编译", "脱壳", "加固", "frida", "xposed", "ida", "ghidra", "jadx", "smali",
                "so 分析", "so 库", "so 文件", ".so", "jni", "hook", "抓包", "协议分析", "协议还原", "签名还原",
                "静态分析", "动态分析", "反调试", "il2cpp 逆向", "游戏安全",
            ),
            skillNames = listOf("frida-workflow", "android-reverse", "reverse-engineering", "mobile-security", "penetration-flow"),
            reason = "逆向/反编译/动态分析相关",
            priority = 16,
        ),
        Rule(
            keywords = listOf("apk", "apks", "xapk", "包分析", "分诊", "加固检测", "脱壳", "dex", "分包", "重打包", "重签名"),
            skillNames = listOf("apk-triage", "android-reverse", "reverse-engineering"),
            reason = "APK 静态分诊相关",
            priority = 19,
        ),
        Rule(
            keywords = listOf("安卓开发", "android 开发", "compose", "kotlin", "gradle", "android studio", "jetpack", "安卓 ui"),
            skillNames = listOf("android-native-dev", "android-ui-automation"),
            reason = "Android 原生开发/UI 相关",
            priority = 12,
        ),
        Rule(
            keywords = listOf("前端", "网页", "网站", "web", "html", "css", "javascript", "typescript", "react", "vue", "小程序"),
            skillNames = listOf("frontend", "ui-craft"),
            reason = "前端/Web 相关",
            priority = 10,
        ),
        Rule(
            keywords = listOf("后端", "api", "接口", "数据库", "服务器", "rest", "微服务", "部署"),
            skillNames = listOf("fullstack-dev", "api-design", "backend-testing"),
            reason = "后端/接口相关",
            priority = 8,
        ),
        Rule(
            // 2026-11-15 定位收敛：渗透是主航道之一，优先级对齐逆向大组（原 8 分会被通用规则稀释）。
            keywords = listOf(
                "渗透", "漏洞", "安全测试", "代码审计", "越权", "注入测试",
                "端口扫描", "nmap", "burp", "sqlmap", "弱口令", "提权", "内网", "shell 反弹",
                "渗透测试", "红队", "pentest",
            ),
            skillNames = listOf("penetration-flow", "mobile-security", "security"),
            reason = "渗透/安全测试/审计相关",
            priority = 15,
        ),
        Rule(
            keywords = listOf("调试", "报错", "崩溃", "闪退", "内存泄漏", "性能", "卡顿", "内存占用"),
            skillNames = listOf("systematic-debugging", "memory-leak-debugging", "code-review"),
            reason = "调试/性能相关",
            priority = 6,
        ),
    )

    /**
     * @param text 用户本轮输入（不含系统提示词）
     * @param catalog 已启用技能
     * @return 最多 [limit] 个命中，按分数降序；无命中返回空列表
     */
    fun route(text: String, catalog: List<SkillEntity>, limit: Int = 2): List<Match> =
        rank(text, catalog).take(limit.coerceIn(0, MAX_MATCHES))

    /** 打分但不截断（routeForMode 需要更大的候选池做领域加权，最终注入仍受 [MAX_MATCHES] 约束）。 */
    private fun rank(text: String, catalog: List<SkillEntity>): List<Match> {
        val t = text.lowercase().trim()
        if (t.length < 4) return emptyList()
        if (t.contains("不用技能") || t.contains("不要用技能") || t.contains("别用技能")) return emptyList()
        val available = catalog.filter { it.enabled && it.content.isNotBlank() }
        if (available.isEmpty()) return emptyList()
        val byName = available.associateBy { it.name.lowercase() }
        val scores = LinkedHashMap<String, Int>()
        val reasons = HashMap<String, String>()

        for (rule in rules) {
            val hits = rule.keywords.count { t.contains(it) }
            if (hits == 0) continue
            for (name in rule.skillNames) {
                val key = name.lowercase()
                if (!byName.containsKey(key)) continue
                scores[key] = (scores[key] ?: 0) + hits * 10 + rule.priority
                if (reasons[key] == null) reasons[key] = rule.reason
            }
        }

        // 第三方/用户自装技能：名字在输入里被直接提到，也加载（权重低，避免误伤领域规则）。
        for (skill in available) {
            val key = skill.name.lowercase()
            if (key.length >= 2 && t.contains(key)) {
                scores[key] = (scores[key] ?: 0) + 5
                if (reasons[key] == null) reasons[key] = "任务里提到了技能名"
            }
        }

        return scores.entries
            .sortedByDescending { it.value }
            .mapNotNull { e -> byName[e.key]?.let { Match(it, reasons[e.key] ?: "相关领域", e.value) } }
    }

    /**
     * 2026-11-07 第二轮：按**模式领域**路由技能。
     *
     * - 日常：沿用通用关键词路由（不强行塞领域技能）；
     * - 开发/逆向：先在通用路由结果里给"本领域技能"加权；如果一个本领域技能都没命中，
     *   按能力包 preferredSkills 兜底加载（逆向必须至少有领域技能陪跑，否则等于没切换模式）。
     *
     * 只加载已安装/已启用且正文非空的技能；返回上限仍由调用方控制（省 token）。
     */
    fun routeForMode(
        mode: com.mobileagent.agent.AgentLevel,
        text: String,
        catalog: List<SkillEntity>,
        limit: Int = 3,
    ): List<Match> {
        if (mode != com.mobileagent.agent.AgentLevel.DEVELOP && mode != com.mobileagent.agent.AgentLevel.REVERSE) {
            return route(text, catalog, limit)
        }
        val available = catalog.filter { it.enabled && it.content.isNotBlank() }
        if (available.isEmpty()) return emptyList()
        val preferred = ModeCapabilityPacks.preferredSkills(mode).map { it.lowercase() }.toSet()
        // 先取比目标数量更大的候选池，再做领域加权；最终注入量仍由 MAX_MATCHES 硬顶。
        val generic = rank(text, catalog).take((limit * 2).coerceAtLeast(limit))
        val boosted = generic
            .map { m -> if (m.skill.name.lowercase() in preferred) m.copy(score = m.score + 100) else m }
            .sortedByDescending { it.score }
            .take(limit.coerceIn(0, MAX_MATCHES))
        if (mode == com.mobileagent.agent.AgentLevel.REVERSE) {
            val t = text.lowercase()
            // 依次尝试专精规则，直到命中一个"已安装"的技能（技能包名字可能随云端更新，不能一条不中就直接放弃）。
            val specific = reverseDomainRules.asSequence()
                .filter { rule -> rule.keywords.any { t.contains(it) } }
                .mapNotNull { rule -> available.firstOrNull { it.name.equals(rule.skill, ignoreCase = true) } }
                .map { skill -> Match(skill, "逆向专精（" + text.take(12) + "）", 300) }
                .firstOrNull()
            if (specific != null) {
                if (boosted.any { it.skill.name.lowercase() in preferred }) {
                    return (listOf(specific) + boosted)
                        .distinctBy { it.skill.name.lowercase() }
                        .take(limit.coerceIn(0, MAX_MATCHES))
                }
            }
        }
        if (boosted.any { it.skill.name.lowercase() in preferred }) return boosted
        // 领域技能一个都没命中（用户说法很泛/很怪）→ 按能力包兜底，保证"选了什么模式就用什么领域的打法"。
        val fallback = ModeCapabilityPacks.preferredSkills(mode)
            .mapNotNull { name -> available.firstOrNull { it.name.equals(name, ignoreCase = true) } }
            .distinctBy { it.name.lowercase() }
            .take(if (mode == com.mobileagent.agent.AgentLevel.REVERSE) 2 else 1)
            .map { Match(it, "领域能力包兜底（" + mode.label + "）", 1) }
        return (fallback + boosted).distinctBy { it.skill.name.lowercase() }.take(limit.coerceIn(0, MAX_MATCHES))
    }

    /** 注入系统提示词的一节（纯函数，便于测试文案）。 */
    fun renderSection(matches: List<Match>): String {
        if (matches.isEmpty()) return ""
        return buildString {
            appendLine("### 技能路由器：本轮自动预载的技能（全文已在此，可直接按全文执行；未预载的用 use_skill 读全文）")
            for (m in matches) {
                appendLine("#### /" + m.skill.name + "（加载依据：" + m.reason + "）")
                appendLine(m.skill.content.trim().take(MAX_CHARS_PER_SKILL))
                if (m.skill.content.trim().length > MAX_CHARS_PER_SKILL) {
                    appendLine("…（技能正文较长，已截断；需要完整步骤可用 use_skill 读取）")
                }
            }
        }
    }
}
