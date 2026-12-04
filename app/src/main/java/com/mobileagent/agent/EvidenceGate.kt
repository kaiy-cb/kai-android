package com.mobileagent.agent

/**
 * 证据闸门：防止"命令没报错 = 做完了"。
 *
 * 规则（纯状态机，AgentLoop 每次工具调用后喂给它）：
 * - 改文件 / 执行会改变环境的命令 → 记为「有改动」；
 * - 之后的 read_file / list_dir / screenshot / apk_info，或 tests/build/校验类命令 → 记为「已验证」；
 * - 模型准备收尾时，如果最后一次改动之后没有验证证据 → 打回一次，要求先补验证；
 *   再收尾还不验证就放行，但明确告诉用户"未检测到验证证据"。
 *
 * 只对「真的动了东西」的任务生效：纯问答/只读调研不会触发。
 */
object EvidenceGate {

    data class State(
        val mutated: Boolean = false,
        val lastMutationStep: Int = -1,
        val lastVerifyStep: Int = -1,
        /** UI/网页类任务专用：是否真的截图/做过结构 diff（光读文件不算验收）。 */
        val uiVerified: Boolean = false,
        /**
         * 最近一次 `accept_check` 是否**失败**（2026-10-29 C 批）。
         *
         * 用途：把"验收没过"变成闸门能看懂的状态 —— 失败＝又改了东西（重新打开证据缺口），
         * 通过＝一次真实验证（清掉缺口）。这样"失败→整改→复验"的闭环**不需要在主循环
         * 里新增任何控制流**（主循环贴着 JVM 64KB 方法上限）。
         */
        val acceptFailed: Boolean = false,
        /**
         * 最近一次**强验收**的步号（2026-11-10 完成判定加固）。
         *
         * 强验收只有四种：accept_check 通过 / 构建或测试命令 exit 0 / browser_assert 通过 /
         * ui_diff 明确一致。read_file、list_dir、截图预览、apk_info 之类只是"看过"，不能再
         * 冒充验收（旧 needsEvidence 仍保留给既有 UI 证据提示用）。
         */
        val lastStrongVerifyStep: Int = -1,
    )

    private val MUTATING_TOOLS = setOf(
        "write_file", "edit_file", "apply_patch",
        // `apply_draft` 是把子代理草稿**一步落到目标路径**的写盘工具
        // （ShellTools.kt 里的 apply_draft，见 ApplyDraftSpec），必须触发"改完要验证"。
        "apply_draft",
        // 审计 2026-10：新增的高危写入类工具同样要触发"改完必须验证"
        "apk_repack_lab", "dex_fix", "android_build", "capture_workbench", "frida_deploy", "frida_run",
        "download_file", "case_finish",
    )

    /** UI/网页验收：只有截图/像素 diff/结构 diff 才算"看过效果"。 */
    private val UI_VERIFY_TOOLS = setOf(
        "screenshot", "ui_diff", "web_structure_diff",
        // 本地 HTML 离屏渲染成 PNG：不需要网络也能拿到"页面长什么样"的证据
        "preview_html",
        // 2026-10-29：网页验收进入"断言时代"——跑通了声明式断言比"看一眼图"更可信，
        // 也更便宜（不用把截图塞进上下文）。这两个必须算"做过 UI 验收"。
        "browser_assert", "browser_probe",
    )

    private val VERIFY_TOOLS = setOf(
        "read_file", "list_dir", "screenshot", "dump_screen", "apk_info", "preview_html",
        // 验收类：UI 截图对比/结构 diff/自检/产物检查都算验证证据
        "ui_diff", "web_structure_diff", "self_test", "apk_analyze", "apk_unpack_check",
        // 2026-10-29：网页结构探针/断言、按任务类型的验收契约，都是"真的验过"
        "browser_probe", "browser_assert", "accept_check",
    )

    /**
     * 构建/测试类 shell 特征：只有这些命令 exit 0 才算强验收。
     * 注意 `ls`/`cat`/`grep`/`--version` 这类只读命令不算（它们是弱证据）。
     */
    private val STRONG_COMMAND = Regex(
        "(?i)(gradle|assemble|:app:test|pytest|unittest|\\bmvn\\b|\\bmake\\b|\\bcmake\\b|" +
            "\\bnpm\\s+(run\\s+)?(test|build)\\b|\\bcargo\\s+(build|test)\\b|\\bgo\\s+(build|test)\\b|" +
            "\\bjavac\\b|\\bkotlinc\\b|\\bd8\\b|\\bapktool\\b|\\baapt2?\\b|\\blint\\b|\\bswiftc\\b)",
    )

    /** `gradle --version` 只证明工具装了，不证明这次改动可用：版本查询不算强验收。 */
    private val VERSION_ONLY = Regex("(?i)(--version|\\s-v\\b)")

    /** ui_diff 只有输出「两张图基本一致」才算明确通过；有可见变化只是报告，不是验收。 */
    private const val UI_DIFF_PASS_MARK = "两张图基本一致"

    /** 只读/验证类 shell 特征（出现在命令里即视为验证手段）。 */
    private val VERIFY_COMMAND = Regex(
        "(?i)(pytest|gradle|assemble|:app:test|unittest|--version|sha256sum|md5sum|diff |" +
            "\\bls\\b|\\bcat\\b|\\bhead\\b|\\btail\\b|\\bwc\\b|\\bgrep\\b|\\brg\\b|" +
            "\\bstat\\b|\\bfile\\b|unzip -l|aapt|dexdump|xxd|od -c|python3? -c)",
    )

    /**
     * 说明：**这里曾经有一个 `MUTATING_COMMAND` 正则**（靠 shell 关键词判"改了东西"）。
     * 2026-10-27 整改（P0-4b）已删掉那条判定路径：真机误报过一次 `ls | sort | head` 因为命令里
     * 出现 mkdir/cp 就被标成"改了东西但没验证"。现在"改动"只由两件事判定：
     * ① 写文件类工具（[MUTATING_TOOLS]）；② 本轮检查点清单里真实新增的文件。
     * shell 只用来识别"验证动作"（[VERIFY_COMMAND]）。**别再把它加回来。**
     */

    private fun commandOf(argumentsJson: String): String? {
        // arguments 是模型返回的 JSON 字符串；只做轻量提取，不依赖序列化库。
        val marker = "\"command\""
        val i = argumentsJson.indexOf(marker)
        if (i < 0) return null
        val colon = argumentsJson.indexOf(':', i + marker.length)
        if (colon < 0) return null
        var start = colon + 1
        while (start < argumentsJson.length && argumentsJson[start].isWhitespace()) start++
        if (start >= argumentsJson.length || argumentsJson[start] != '\"') return null
        val sb = StringBuilder()
        var j = start + 1
        while (j < argumentsJson.length) {
            val c = argumentsJson[j]
            when {
                c == '\\' && j + 1 < argumentsJson.length -> {
                    sb.append(argumentsJson[j + 1]); j += 2
                }
                c == '\"' -> return sb.toString()
                else -> { sb.append(c); j++ }
            }
        }
        return null
    }

    /** 每次工具执行完成（ok=true）后调用，返回新状态。 */
    fun onTool(name: String, argumentsJson: String, ok: Boolean, step: Int): State = onTool(State(), name, argumentsJson, ok, step)

    /**
     * 记录一次工具结果。
     *
     * [fileChanged]（2026-10 审计 P1：改动判定接入 RunCheckpointStore）：
     * 本轮任务有检查点清单时，AgentLoop 会在文件工具执行后对比清单新增条目，
     * **真实发生的文件变化**是最可信的"改动"信号——即使工具名不在写入白名单里
     * （例如通过 shell/插件间接写盘），也能触发"改完必须验证"。
     * 没有检查点（或对比失败）时退回原来的工具名/命令关键词判定。
     */
    fun onTool(
        state: State,
        name: String,
        argumentsJson: String,
        ok: Boolean,
        step: Int,
        fileChanged: Boolean = false,
        /** 工具的真实输出：ui_diff 靠文案判断"明确一致"，别的工具可忽略。 */
        output: String? = null,
    ): State {
        // 验收契约（2026-10-29 C 批）：accept_check 的结果直接改变闸门状态。
        // 通过 = 一次真实验证（清掉缺口）；失败 = 又改了东西（重新打开缺口，任务会被打回）。
        // 注意必须在 `if (!ok) return state` **之前**——失败也要被记录，否则"验收失败"等于没发生。
        if (name == "accept_check") {
            return if (ok) {
                // accept_check 通过 = 强验收（验收契约本身就是"可核验的通过/失败"）。
                state.copy(
                    lastVerifyStep = step,
                    uiVerified = true,
                    acceptFailed = false,
                    lastStrongVerifyStep = step,
                )
            } else {
                state.copy(mutated = true, lastMutationStep = step, acceptFailed = true)
            }
        }
        if (!ok) return state
        if (fileChanged) return state.copy(mutated = true, lastMutationStep = step)
        if (name in MUTATING_TOOLS) return state.copy(mutated = true, lastMutationStep = step)
        // 强验收（2026-11-10）：只有真的"验过结果"才允许写 lastStrongVerifyStep。
        // 必须放在写盘分支之前：browser_assert / ui_diff / run_shell 都不是写工具。
        if (isStrongVerify(name, argumentsJson, ok = true, output = output)) {
            return state.copy(
                lastVerifyStep = step,
                uiVerified = if (name in UI_VERIFY_TOOLS || name == "ui_diff" || name == "browser_assert") {
                    true
                } else {
                    state.uiVerified
                },
                lastStrongVerifyStep = step,
            )
        }
        if (name in UI_VERIFY_TOOLS) return state.copy(lastVerifyStep = step, uiVerified = true)
        if (name in VERIFY_TOOLS) return state.copy(lastVerifyStep = step)
        if (name == "run_shell") {
            val cmd = commandOf(argumentsJson) ?: return state
            // 2026-10-27 整改（P0-4b）：**不再凭 shell 关键词判"改动了东西"**。
            // 真机误报：一条 `ls | sort | head` 的只读查询，因为命令里出现过 mkdir/cp
            // 就被标成"改了东西但没验证"，用户在纯问答后看到「⚠ 本轮改动没有留下验收证据」。
            // 现在"改动"只由两件事判定：① 写文件类工具；② 检查点清单里真实新增的文件。
            // shell 只用来识别"验证动作"（跑测试、读回、diff）。
            return if (VERIFY_COMMAND.containsMatchIn(cmd)) state.copy(lastVerifyStep = step) else state
        }
        return state
    }

    /** 强验收判定（ok 必须为 true；失败的结果永远不会被当成验收）。 */
    fun isStrongVerify(
        name: String,
        argumentsJson: String,
        ok: Boolean,
        output: String? = null,
    ): Boolean {
        if (!ok) return false
        return when (name) {
            "accept_check" -> true
            "browser_assert" -> true
            "ui_diff" -> output?.contains(UI_DIFF_PASS_MARK) == true
            "run_shell" -> commandOf(argumentsJson)?.let { cmd ->
                STRONG_COMMAND.containsMatchIn(cmd) && !VERSION_ONLY.containsMatchIn(cmd)
            } == true
            else -> false
        }
    }

    /** 收尾时是否还缺"改动后的验证证据"。 */
    /** UI/网页任务：改了东西但没有截图/结构 diff → 还需要验收证据。 */
    fun needsUiEvidence(state: State): Boolean = state.mutated && !state.uiVerified

    fun needsEvidence(state: State): Boolean =
        state.mutated && state.lastVerifyStep <= state.lastMutationStep

    /**
     * 完成判定用的强验收缺口（2026-11-10）：有写入、但最后一次写入之后没有强验收。
     * read_file / list_dir / 截图等弱证据在 [lastStrongVerifyStep] 上不留痕，因此不再冒充验收。
     */
    fun needsStrongEvidence(state: State): Boolean =
        state.mutated && state.lastStrongVerifyStep <= state.lastMutationStep

    /** 强验收倒计时/打回话术：只讲用户能核验的结果，不暴露内部评分机制。 */
    fun strongInstruction(): String =
        "【客户端·验收要求】本轮有改动，但还没有可核验的验收。至少完成一项：" +
            "accept_check 通过、构建/测试命令成功（exit 0）、browser_assert 通过、ui_diff 明确一致。" +
            "读文件/列目录/截图预览不算验收；确实无法验收就如实说明缺什么，不要宣称已完成。"

    /** 打回给模型的要求（作为一轮 user 指令，不落库）。 */
    /** UI 任务专用验收指令（比通用版更明确："光读文件不算看过效果"）。 */
    /** 2026-10-28：两段正文由云端内容包下发（gate.evidence_ui / gate.evidence），本地只留短兜底。 */
    fun uiInstruction(): String = CloudText.text(
        "gate.evidence_ui",
        "【验收闸门】先留 screenshot / ui_diff / preview_html 证据再收尾。",
    ) + "\n" + AcceptanceGate.acceptanceHint()

    fun instruction(): String = CloudText.text(
        "gate.evidence",
        "【证据闸门】先验证再收尾：读回文件/跑测试/截图，别用「我觉得好了」代替。",
    ) + "\n" + AcceptanceGate.acceptanceHint()
}
