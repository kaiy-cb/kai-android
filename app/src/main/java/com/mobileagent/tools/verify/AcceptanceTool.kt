package com.mobileagent.tools.verify

import android.content.Context
import com.mobileagent.browser.BrowserDiagnostics
import com.mobileagent.browser.BrowserSession
import com.mobileagent.execution.ShellExecutor
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.int
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.shell.ShellTools
import com.mobileagent.tools.str
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.serialization.json.JsonObject

/**
 * `accept_check`：按任务类型跑一套**机器可判**的验收，返回 PASS/FAIL，失败即"不许交付"。
 *
 * 设计动机（用户原话）："它自己做的游戏哪里没做好，它好像就不会看……能跑就行"。
 * 根因不是模型不想验，而是**没有可判定的标准**——所以这里把标准写成代码：
 * - web：控制台 error / 网络失败 / 横向溢出 / 坏图 / 可点元素尺寸 / 页面是否空白
 * - app/game：崩溃日志 / ANR / 掉帧率 / 音频轨道（需要 root 才能读系统信息 → 没 root 就显式跳过）
 * - script：构建/测试退出码
 * - apk：产物存在且非空
 *
 * 与 `browser_assert` 的分工：`browser_assert` 是"针对当前网页跑指定断言"；
 * `accept_check` 是"按任务类型跑**整套契约**"，并明确把没条件验的项标成 ⏭ 而不是 ✅。
 */
class AcceptanceTool @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shell: ShellExecutor,
) : AgentTool {

    override val name = "accept_check"

    override val description =
        "按任务类型跑**机器可判的验收**，返回 PASS/FAIL；失败就说明还没做完，先整改再交付。" +
            "kind=web（默认：控制台 error/网络失败/横向溢出/坏图/可点元素）、" +
            "app/game（崩溃日志/ANR/掉帧率/音频；需 root，没 root 会显式跳过）、" +
            "script（退出码）、apk（产物非空）。" +
            "不能判定的项（美观/视觉层次）会写「需人工/截图」，不会假装通过。"

    override val risk = ToolRisk.LOW

    override val parameters = schemaObject(
        properties = mapOf(
            "kind" to prop("string"),
            "package" to prop("string"),
            "exit_code" to prop("integer"),
            "expect_output" to prop("string"),
            "artifact_path" to prop("string"),
            "user_hint" to prop("string"),
        ),
    )

    override suspend fun execute(args: JsonObject): ToolResult {
        val kind = AcceptanceContract.inferKind(
            explicit = args.str("kind"),
            browserOpen = BrowserSession.isOpen(),
            packageName = args.str("package"),
            exitCode = args.int("exit_code"),
            artifactPath = args.str("artifact_path"),
            userTextHint = args.str("user_hint"),
        )
        if (kind == TaskKind.AUTO) {
            return ToolResult.error(
                "无法判断任务类型。请显式传 kind：" +
                    "web / app / game / script / apk；或补齐参数（web 先 browser_open，app 传 package，" +
                    "构建传 exit_code，产物传 artifact_path）。\n\n" +
                    AcceptanceContract.renderChecklist(TaskKind.WEB) + "\n\n" +
                    AcceptanceContract.renderChecklist(TaskKind.APP),
            )
        }
        val checks = try {
            when (kind) {
                TaskKind.WEB -> checkWeb()
                TaskKind.APP, TaskKind.GAME -> checkApp(kind, args.str("package"))
                TaskKind.SCRIPT -> checkScript(args.int("exit_code"), args.str("expect_output"))
                TaskKind.APK -> checkApk(args.str("artifact_path"))
                TaskKind.AUTO -> emptyList()
            }
        } catch (t: Throwable) {
            // 验收工具自己崩了，绝不能"看起来像通过"——直接 error 并把原因说清楚。
            android.util.Log.e("KAI", "accept_check failed", t)
            return ToolResult.error(
                "验收执行失败（" + t.javaClass.simpleName + "：" + (t.message ?: "未知") + "）。" +
                    "这不代表通过，修好环境后请重跑 accept_check。",
            )
        }
        val verdict = Verdict(kind, checks)
        // D 批：把验收结果落成**可回看、可分享**的报告文件（交付物）。
        // 只躺在工具卡里的验收结果，长任务一滚就没了，也没法拿去复核/交付。
        val extras = buildList {
            if (kind == TaskKind.WEB && BrowserSession.isOpen()) {
                // 必须用线程安全的 urlNow()：WebView 只能在主线程访问，
                // 用 currentUrl() 会抛 "A WebView method was called on thread ..."（真机 bug）。
                BrowserSession.urlNow()?.takeIf { it.isNotBlank() }?.let { add("页面：" + it) }
            }
            args.str("package")?.takeIf { it.isNotBlank() }?.let { add("包名：" + it) }
            args.str("artifact_path")?.takeIf { it.isNotBlank() }?.let { add("产物：" + it) }
            args.int("exit_code")?.let { add("退出码：" + it) }
            com.mobileagent.tools.RunContextHolder.runTag?.takeIf { it.isNotBlank() }
                ?.let { add("运行标记：" + it) }
        }
        val reportPath = writeReport(kind, checks, extras)
        val report = buildString {
            append(verdict.render())
            append("\n\n验收清单（本类任务该做到的）：\n")
            append(AcceptanceContract.checklist(kind).joinToString("\n") { "- $it" })
            if (reportPath != null) {
                append("\n\n📄 验收报告：" + reportPath + "\n（Markdown，可打开/分享；报告反映执行这一刻的状态）")
            } else {
                append("\n\n（提示）验收报告落盘失败，但上面的结论仍然有效。")
            }
        }
        return if (verdict.passed) ToolResult.ok(report) else ToolResult.error(report)
    }

    /**
     * 写验收报告到会话目录 `KAI/sessions/<会话>/accept/验收-<时间>-<类型>.md`。
     *
     * 失败不报错（落盘失败不能影响验收结论本身），返回 null 由调用方提示。
     */
    private suspend fun writeReport(
        kind: TaskKind,
        checks: List<CheckResult>,
        extras: List<String>,
    ): String? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching {
            val now = java.util.Date()
            val human = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(now)
            val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(now)
            val dir = java.io.File(
                com.mobileagent.data.repo.KaiHome.sessionDir(context, com.mobileagent.tools.RunContextHolder.conversationId),
                "accept",
            ).apply { mkdirs() }
            val file = java.io.File(dir, AcceptanceReport.fileName(kind, stamp))
            file.writeText(AcceptanceReport.render(kind, checks, human, extras))
            file.absolutePath
        }.getOrNull()
    }

    // ────────────────────────────── web ──────────────────────────────

    private suspend fun checkWeb(): List<CheckResult> {
        if (!BrowserSession.isOpen()) {
            return listOf(
                CheckResult.skip("网页验收", "内置浏览器没打开：先 browser_open 打开页面再验收"),
            )
        }
        if (!BrowserSession.awaitReady()) {
            return listOf(CheckResult.skip("网页验收", "页面还没加载完成（等 5 秒仍无内容）"))
        }
        val probe = BrowserSession.probe()
            ?: return listOf(CheckResult.skip("网页验收", "探针取不到结果（页面可能空白或被站点拦截）"))
        val consoleErrors = BrowserSession.consoleErrors()
        val networkErrors = BrowserSession.networkErrors()
        val specs = BrowserDiagnostics.defaultSpecs()
        val jsResults = BrowserSession.runAssertions(specs)
        val results = specs.mapIndexed { i, spec ->
            BrowserDiagnostics.nativeVerdict(spec, consoleErrors, networkErrors) ?: jsResults.getOrNull(i)
        }
        val checks = ArrayList<CheckResult>()
        specs.forEachIndexed { i, spec ->
            val r = results.getOrNull(i)
            checks += if (r == null) {
                CheckResult.skip(BrowserDiagnostics.describe(spec), "断言没拿到结果（页面可能在跳转）")
            } else {
                CheckResult(BrowserDiagnostics.describe(spec), r.passed, r.detail)
            }
        }
        // 额外两条结构性判断（不属于"断言类型"，但验收必须有）
        checks += if (probe.looksEmpty) {
            CheckResult.fail("页面不是空白", "既没有文字也没有可点元素/图片（textLen=${probe.textLength}）")
        } else {
            CheckResult.pass("页面不是空白", "文本 ${probe.textLength} 字 · 可点 ${probe.clickableCount} 个")
        }
        checks += CheckResult.pass(
            "页面尺寸",
            "视口 ${probe.viewportWidth}x${probe.viewportHeight}，文档 ${probe.docWidth}x${probe.docHeight}",
        )
        return checks
    }

    // ──────────────────────────── app / game ────────────────────────────

    private suspend fun checkApp(kind: TaskKind, packageArg: String?): List<CheckResult> {
        val pkg = packageArg?.trim().orEmpty()
        if (pkg.isEmpty()) {
            return listOf(CheckResult.skip(kind.label + "验收", "缺少 package 参数（要验哪个包？）"))
        }
        // 安全边界（2026-11-01 审计 P0）：package 会进入 root shell 命令，必须先按包名规则校验；
        // 非法参数一律拒绝执行（不拼 shell、不下 root）。见 AcceptanceContract.isValidPackageName。
        if (!AcceptanceContract.isValidPackageName(pkg)) {
            return listOf(
                CheckResult.fail(
                    "包名合法",
                    "package 参数不是合法 Android 包名，已拒绝执行（防命令注入）：$pkg",
                ),
            )
        }
        val root = shell.hasRoot()
        val checks = ArrayList<CheckResult>()

        // 1) 崩溃日志（crash buffer）
        val crash = shell.exec("logcat -d -b crash -t 600", asRoot = root, timeoutMs = 12_000)
        if (!root) {
            checks += CheckResult.skip("没有崩溃", "读系统日志需要 root；当前无 root，无法取证")
        } else if (!crash.ok) {
            checks += CheckResult.skip("没有崩溃", "logcat 读取失败：" + crash.summary(200))
        } else {
            val lines = AcceptanceContract.crashLines((crash.stdout + crash.stderr), pkg)
            checks += if (lines.isEmpty()) {
                CheckResult.pass("没有崩溃", "crash buffer 近 600 行无该包崩溃栈")
            } else {
                CheckResult.fail("没有崩溃", "发现崩溃：" + lines.first().take(160))
            }
        }

        // 2) ANR
        if (root) {
            val anr = shell.exec("dumpsys activity lastanr", asRoot = true, timeoutMs = 12_000)
            if (!anr.ok) {
                checks += CheckResult.skip("没有 ANR", "读取 lastanr 失败：" + anr.summary(160))
            } else {
                checks += if (AcceptanceContract.anrMentions((anr.stdout + anr.stderr), pkg)) {
                    CheckResult.fail("没有 ANR", "最近一次 ANR 涉及 $pkg")
                } else {
                    CheckResult.pass("没有 ANR", "最近一次 ANR 不是该包")
                }
            }
        } else {
            checks += CheckResult.skip("没有 ANR", "需要 root 读取 lastanr")
        }

        // 3) 帧率（只对跑起来的应用有意义）
        if (root) {
            val gfx = shell.exec("dumpsys gfxinfo ${ShellTools.shQuote(pkg)}", asRoot = true, timeoutMs = 15_000)
            val pct = if (gfx.ok) AcceptanceContract.parseJankyPercent((gfx.stdout + gfx.stderr)) else null
            val frames = if (gfx.ok) AcceptanceContract.parseTotalFrames((gfx.stdout + gfx.stderr)) else null
            checks += when {
                !gfx.ok -> CheckResult.skip("帧率达标", "dumpsys gfxinfo 失败：" + gfx.summary(160))
                pct == null -> CheckResult.skip("帧率达标", "没有帧统计（应用可能还没渲染过界面）")
                (frames ?: 0) < 20 -> CheckResult.skip("帧率达标", "只采到 ${frames ?: 0} 帧，样本太少")
                pct <= 8.0 -> CheckResult.pass("帧率达标", "掉帧 $pct%（≤8% 视为可接受）")
                else -> CheckResult.fail("帧率达标", "掉帧 $pct%（>8%，需要优化或减少主线程工作）")
            }
        } else {
            checks += CheckResult.skip("帧率达标", "需要 root 执行 dumpsys gfxinfo")
        }

        // 4) 音频（只有游戏/媒体类要求）
        // 2026-10-29 真机内测修复：旧版只看 dumpsys audio 里有没有 "state:started"，
        // 别的 App（后台音乐/播放器）在放音就会被算成"这个游戏有声音"—— 假通过。
        // 现在先查目标包的 uid，只认该 uid 的活跃音频；拿不到 uid 就 SKIP，绝不冒充。
        if (kind == TaskKind.GAME) {
            if (root) {
                val audio = shell.exec("dumpsys audio", asRoot = true, timeoutMs = 12_000)
                // uid 用 `pm list packages -U` 取（真机实测 dumpsys package 不一定带 userId 行）
                val pmList = if (pkg.isNotBlank()) {
                    shell.exec("pm list packages -U ${ShellTools.shQuote(pkg)}", asRoot = false, timeoutMs = 10_000)
                } else {
                    null
                }
                var uid = pmList?.let {
                    if (it.ok) AcceptanceContract.packageUidFromPm(it.stdout + it.stderr) else null
                }
                if (uid == null && pkg.isNotBlank()) {
                    // 退化路径：老系统/被裁剪的 pm 再试 dumpsys
                    val pkgDump = shell.exec("dumpsys package ${ShellTools.shQuote(pkg)}", asRoot = true, timeoutMs = 12_000)
                    uid = pkgDump?.let {
                        if (it.ok) AcceptanceContract.packageUid(it.stdout + it.stderr) else null
                    }
                }
                val active = if (audio.ok) {
                    if (uid != null) {
                        AcceptanceContract.activeAudioForUid(audio.stdout + audio.stderr, uid)
                    } else {
                        null
                    }
                } else {
                    null
                }
                checks += when {
                    !audio.ok -> CheckResult.skip("有声音输出", "读取 dumpsys audio 失败：" + audio.summary(160))
                    uid == null -> CheckResult.skip(
                        "有声音输出",
                        "拿不到 $pkg 的 uid，无法判断音频归属（旧版全局判定会把别的 App 音乐算成它的，已弃用）",
                    )

                    active == true -> CheckResult.pass("有声音输出", "该应用（uid=$uid）的音频轨道处于播放状态")
                    active == false -> CheckResult.fail(
                        "有声音输出",
                        "该应用（uid=$uid）当前没有活跃音频 —— 若游戏本来就无声，请在任务说明里写清楚，" +
                            "否则先触发一次音效再验收（静音/未触发都会判失败）",
                    )

                    else -> CheckResult.skip(
                        "有声音输出",
                        "audio players 段解析不到（系统版本差异），无法判定该应用是否在出声",
                    )
                }
            } else {
                checks += CheckResult.skip("有声音输出", "需要 root 读取音频状态")
            }
        }
        return checks
    }

    // ──────────────────────────── script ────────────────────────────

    private fun checkScript(exitCode: Int?, expectOutput: String?): List<CheckResult> {
        if (exitCode == null) {
            return listOf(
                CheckResult.skip("命令退出码为 0", "缺少 exit_code：先把构建/测试跑完，把退出码传进来"),
            )
        }
        val checks = ArrayList<CheckResult>()
        checks += if (exitCode == 0) {
            CheckResult.pass("命令退出码为 0")
        } else {
            CheckResult.fail("命令退出码为 0", "实际退出码 $exitCode：先修到 0 再交付")
        }
        val expect = expectOutput?.trim().orEmpty()
        if (expect.isNotEmpty()) {
            checks += CheckResult.skip("输出包含预期内容", "需要在 run_shell 输出里核对：$expect")
        }
        return checks
    }

    // ──────────────────────────── apk ────────────────────────────

    private suspend fun checkApk(path: String?): List<CheckResult> {
        val p = path?.trim().orEmpty()
        if (p.isEmpty()) {
            return listOf(CheckResult.skip("产物存在且非空", "缺少 artifact_path"))
        }
        // 安全边界：artifact_path 同样是模型参数，不允许原样拼进 shell（防命令注入）。
        val q = ShellTools.shQuote(p)
        val r = shell.exec("[ -s $q ] && echo EXISTS_SIZE=$(wc -c < $q)", asRoot = false, timeoutMs = 8_000)
        return if (r.ok && (r.stdout + r.stderr).contains("EXISTS")) {
            listOf(CheckResult.pass("产物存在且非空", (r.stdout + r.stderr).trim().take(120)))
        } else {
            listOf(CheckResult.fail("产物存在且非空", "找不到或为空：$p"))
        }
    }
}
