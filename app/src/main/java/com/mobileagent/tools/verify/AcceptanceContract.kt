package com.mobileagent.tools.verify

/**
 * 验收契约（纯逻辑，可单测）。
 *
 * 为什么需要它（2026-10-29 用户反馈"能跑就行就交付了，它不会自己看哪里没做好"）：
 * "做完"这件事以前只由**模型自己说**——它说完成了就是完成了。证据闸门（EvidenceGate）
 * 只检查"改动之后有没有做过一个验证动作"（读一次文件、截一张图都算），**不判断结果好不好**。
 *
 * 这里补的是中间那一层：**把"什么算做完"写成机器可判的检查项**，
 * 由工具跑出 PASS/FAIL，再驱动整改。检查项全部是确定性的（退出码、崩溃日志、
 * 掉帧率、音频轨道、console error、元素是否可见），不靠模型"觉得"。
 *
 * 诚实边界：这里只覆盖"可判定"的验收。UI 美观/配色/视觉层次不可判定，
 * 仍需截图 + 人眼（或视觉模型）判断——那部分由视觉兜底负责，不冒充机器验收。
 */
enum class TaskKind(val id: String, val label: String) {
    WEB("web", "网页/前端"),
    APP("app", "Android App"),
    GAME("game", "游戏"),
    SCRIPT("script", "脚本/构建"),
    APK("apk", "APK 产物"),
    AUTO("auto", "自动判断"),
    ;

    companion object {
        fun of(raw: String?): TaskKind {
            val v = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.id == v } ?: AUTO
        }
    }
}

/** 一条验收结果。[skipped]=true 表示"没条件验"，必须显式说明原因，绝不冒充通过。 */
data class CheckResult(
    val title: String,
    val passed: Boolean,
    val detail: String = "",
    val skipped: Boolean = false,
) {
    companion object {
        fun pass(title: String, detail: String = "") = CheckResult(title, true, detail)
        fun fail(title: String, detail: String) = CheckResult(title, false, detail)
        fun skip(title: String, reason: String) = CheckResult(title, false, reason, skipped = true)
    }
}

/** 一次验收的总结论。 */
data class Verdict(
    val kind: TaskKind,
    val checks: List<CheckResult>,
) {
    val failures: List<CheckResult> get() = checks.filter { !it.passed && !it.skipped }
    val skipped: List<CheckResult> get() = checks.filter { it.skipped }

    /**
     * 通过 = 没有失败项，且**至少有一条真正执行过**的检查。
     * 全部跳过时不算通过（"没验"不等于"验过了"）。
     */
    val passed: Boolean get() = failures.isEmpty() && checks.any { !it.skipped }

    fun render(): String = buildString {
        appendLine("验收（${kind.label}）：" + if (passed) "✅ 通过" else "❌ 未通过")
        checks.forEach { c ->
            val mark = when {
                c.skipped -> "⏭"
                c.passed -> "✅"
                else -> "❌"
            }
            append(mark).append(' ').append(c.title)
            if (c.detail.isNotBlank()) append("（").append(c.detail).append('）')
            appendLine()
        }
        if (!passed) {
            appendLine()
            if (failures.isEmpty()) {
                appendLine("注意：所有检查都被跳过 —— 等于没有验收。请先补齐验证条件（root/构建产物/浏览器页面）。")
            } else {
                appendLine("必须整改后再验，不能直接交付：")
                failures.take(10).forEach { appendLine("- " + it.title + "：" + it.detail) }
            }
        }
    }.trimEnd()
}

/** 验收契约的纯逻辑：任务类型判定、契约清单、日志解析。 */
object AcceptanceContract {

    /** 每类任务的"什么算做完"（给模型看的清单，也是 accept_check 的依据）。 */
    fun checklist(kind: TaskKind): List<String> = when (kind) {
        TaskKind.WEB -> listOf(
            "页面能打开且不是空白（有文字或可点元素）",
            "控制台没有 error",
            "没有 4xx/5xx 或资源加载失败（CSS/JS/图片 404 会让页面假装正常）",
            "没有横向溢出（手机上一出现就该修）",
            "关键交互元素存在且可见（按钮/输入框/画布）",
            "图片全部加载成功",
            "可点元素不小于 44px（移动端可点性）",
        )

        TaskKind.APP -> listOf(
            "冷启动没有崩溃",
            "运行期间没有 ANR",
            "关键界面元素可见（用 dump_screen 或截图确认）",
            "日志里没有 FATAL/AndroidRuntime 崩溃栈",
        )

        TaskKind.GAME -> listOf(
            "冷启动没有崩溃",
            "可交互（输入/点击有响应）",
            "帧率达标、没有持续掉帧（gfxinfo）",
            "有声音输出（音频轨道活跃）",
            "胜负/结束条件可达成（可脚本化验证）",
            "重开/退出后不崩",
        )

        TaskKind.SCRIPT -> listOf(
            "构建/测试命令退出码为 0",
            "输出里没有失败的用例",
        )

        TaskKind.APK -> listOf(
            "产物存在且非空",
            "能被 apk_info 正常解析（不是半截包）",
        )

        TaskKind.AUTO -> listOf("（自动判断任务类型后按对应契约验收）")
    }

    fun renderChecklist(kind: TaskKind): String = buildString {
        appendLine("「" + kind.label + "」的验收清单（机器可判部分）：")
        checklist(kind).forEach { appendLine("- " + it) }
    }.trimEnd()

    /** 从 `dumpsys gfxinfo` 里取掉帧率（%）。解析不到返回 null。 */
    fun parseJankyPercent(gfxinfo: String): Double? {
        val m = Regex("Janky frames:\\s*\\d+\\s*\\(([\\d.]+)%\\)").find(gfxinfo) ?: return null
        return m.groupValues[1].toDoubleOrNull()
    }

    /** 从 `dumpsys gfxinfo` 里取总帧数。 */
    fun parseTotalFrames(gfxinfo: String): Int? {
        val m = Regex("Total frames rendered:\\s*(\\d+)").find(gfxinfo) ?: return null
        return m.groupValues[1].toIntOrNull()
    }

    /**
     * 从 logcat 里挑出与目标包相关的崩溃行。
     *
     * 只认"FATAL EXCEPTION / AndroidRuntime / 包名 + Exception"这类信号，
     * 不把普通的 E/ 日志当崩溃（否则每次验收都会误报）。
     */
    fun crashLines(logcat: String, packageName: String): List<String> {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return emptyList()
        return logcat.lineSequence()
            .filter { it.isNotBlank() }
            .filter { line ->
                val fatal = line.contains("FATAL EXCEPTION", ignoreCase = true) ||
                    line.contains("AndroidRuntime", ignoreCase = true) ||
                    line.contains("Fatal signal", ignoreCase = true)
                fatal && line.contains(pkg)
            }
            .take(5)
            .toList()
    }

    /** `dumpsys activity lastanr` 里是否提到这个包（= 最近一次 ANR 是它）。 */
    fun anrMentions(lastAnr: String, packageName: String): Boolean {
        val pkg = packageName.trim()
        if (pkg.isEmpty() || lastAnr.isBlank()) return false
        return lastAnr.contains(pkg)
    }

    /**
     * `dumpsys audio` 里是否有活跃播放（**旧版全局判定**）。
     *
     * ⚠️ 2026-10-29 真机内测发现的问题：这是"任意 App 在放音"就为 true —— 后台音乐、
     * 别的播放器都会被算成"游戏有声音"，属于**假通过**。新代码请用
     * [activeAudioForUid]（按 uid 精确判定）；本函数仅作拿不到 uid 时的降级/兼容。
     */
    fun hasActiveAudio(dumpsysAudio: String): Boolean {
        if (dumpsysAudio.isBlank()) return false
        return dumpsysAudio.contains("state:started", ignoreCase = true) ||
            dumpsysAudio.contains("state:active", ignoreCase = true) ||
            dumpsysAudio.contains("player state:started", ignoreCase = true)
    }

    /** 一条 AudioPlaybackConfiguration（`u/pid:<uid>/<pid> ... state:<state>`）。 */
    data class AudioPlayer(val uid: Int, val pid: Int, val state: String) {
        val active: Boolean
            get() = state.equals("started", true) || state.equals("active", true)
    }

    /**
     * 解析 `dumpsys audio` 的 players 段（跨版本兼容：只认 u/pid 与 state 两个字段，
     * 其它字段格式变了也不影响）。
     */
    fun parseAudioPlayers(dumpsysAudio: String): List<AudioPlayer> {
        if (dumpsysAudio.isBlank()) return emptyList()
        val out = ArrayList<AudioPlayer>()
        dumpsysAudio.lineSequence().forEach { line ->
            if (!line.contains("AudioPlaybackConfiguration", ignoreCase = true)) return@forEach
            val uid = Regex("""u/pid:(\d+)/""").find(line)?.groupValues?.get(1)?.toIntOrNull()
                ?: return@forEach
            val pid = Regex("""u/pid:\d+/(\d+)""").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val state = Regex("""state:(\w+)""").find(line)?.groupValues?.get(1).orEmpty()
            out.add(AudioPlayer(uid, pid, state))
        }
        return out
    }

    /**
     * 指定 uid 是否真有活跃音频（= 这个 App 自己在出声，不是别的播放器）。
     *
     * @return true/false；null = 解析不到 players 段（调用方应 SKIP，不能算通过）
     */
    fun activeAudioForUid(dumpsysAudio: String, uid: Int): Boolean? {
        if (uid <= 0) return null
        val players = parseAudioPlayers(dumpsysAudio)
        if (players.isEmpty()) {
            // players 段为空：要么真没人在放，要么这个系统版本格式不同 → 无法判定
            return null
        }
        return players.any { it.uid == uid && it.active }
    }

    /** 从 `dumpsys package <pkg>` 里取 app 的 userId（Android 的 uid = userId + 进程后缀，这里取 userId 即可匹配 u/pid）。 */
    fun packageUid(dumpsysPackage: String): Int? {
        if (dumpsysPackage.isBlank()) return null
        return Regex("""userId=(\d+)""").find(dumpsysPackage)?.groupValues?.get(1)?.toIntOrNull()
    }

    /**
     * 从 `pm list packages -U <pkg>` 取 uid。
     *
     * 2026-10-29 真机实测：Android 15 上 `dumpsys package <pkg>` 开头是 Activity Resolver
     * 表，未必带 `userId=` 行（grep 不到）→ 解析不到 uid 会让音频检查被迫 SKIP。
     * `pm list packages -U` 稳定输出 `package:com.x uid:10576,1010576`，取第一个即可。
     */
    fun packageUidFromPm(pmList: String): Int? {
        if (pmList.isBlank()) return null
        return Regex("""uid:(\d+)""").find(pmList)?.groupValues?.get(1)?.toIntOrNull()
    }

    /**
     * 模型传入的包名是否合法（**安全边界**，纯函数可单测）。
     *
     * 为什么必须有这一层（2026-11-01 审计 P0）：accept_check 的 `package` 参数会被直接拼进
     * root shell（`dumpsys package $pkg` 等），而该工具 risk=LOW、不弹审批 → 一个被网页/文件
     * 提示注入污染的模型参数就能变成 root 命令注入。这里按 Android 包名规则只放行
     * 「至少两段、每段以字母开头、只含字母/数字/下划线、点分隔」。
     */
    fun isValidPackageName(raw: String?): Boolean {
        val p = raw?.trim().orEmpty()
        return p.isNotEmpty() && PACKAGE_NAME_PATTERN.matches(p)
    }

    private val PACKAGE_NAME_PATTERN = Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+""")

    /** 自动判断任务类型（模型没传 kind 时）。顺序有讲究：先看证据，再看语义。 */
    fun inferKind(
        explicit: String?,
        browserOpen: Boolean,
        packageName: String?,
        exitCode: Int?,
        artifactPath: String?,
        userTextHint: String?,
    ): TaskKind {
        val explicitKind = TaskKind.of(explicit)
        if (explicitKind != TaskKind.AUTO) return explicitKind
        val hint = userTextHint.orEmpty()
        if (browserOpen) return TaskKind.WEB
        if (!packageName.isNullOrBlank()) {
            return if (hint.contains("游戏") || hint.contains("game", ignoreCase = true)) {
                TaskKind.GAME
            } else {
                TaskKind.APP
            }
        }
        if (exitCode != null) return TaskKind.SCRIPT
        if (!artifactPath.isNullOrBlank()) return TaskKind.APK
        return TaskKind.AUTO
    }
}
