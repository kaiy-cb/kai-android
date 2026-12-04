package com.mobileagent.frida

import android.content.Context
import com.mobileagent.cases.CaseEvidence
import com.mobileagent.cases.CaseStore
import com.mobileagent.data.repo.CloudPackStore
import com.mobileagent.execution.LinuxEnv
import com.mobileagent.execution.ShellExecutor
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.int
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonObject

/** 云端领域正文（Frida 引导/命令说明）：断网/未登录时用极短中性兜底，绝不阻断工具。 */
private fun guideText(key: String, fallback: String): String =
    CloudPackStore.text(key) ?: fallback

/**
 * Frida 动态分析工作台：环境检查 → 模板脚本 → 命令生成 → 受控执行，全程落案件证据链。
 *
 * 边界：只服务于用户拥有/已授权的 App 与设备；frida_run 是真正的动态插桩，
 * 风险 HIGH（自动审核也会问一次），执行结果自动归档进当前案件。
 *
 * 防拆包（2026-10-28）：引导/命令说明/下一步等**领域正文**来自云端内容包
 * （`CloudPackStore.text("frida.guide.*")`）；本地只留 ≤40 字中性兜底，
 * 断网/未登录时工具照常执行，只是提示更短。
 */
@Singleton
class FridaTools @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shell: ShellExecutor,
    private val cases: CaseStore,
) {

    fun all(): List<AgentTool> = listOf(
        FridaEnvTool(context, shell, cases),
        FridaTemplateTool(cases),
        FridaCommandsTool(cases),
        FridaRunTool(context, shell, cases),
    )

    companion object {
        const val RELEASES_URL = "https://github.com/frida/frida/releases"

        /** 模板脚本解析：显式路径 > 当前案件里的同名文件 > 模板 id。 */
        fun resolveScript(raw: String?, cases: CaseStore): Pair<File, String>? {
            val value = raw?.trim().orEmpty()
            if (value.isEmpty()) return null
            val direct = File(value)
            if (value.contains("/") && direct.isFile) return direct to "path"
            val dir = cases.currentDir()
            if (dir != null) {
                val local = File(dir, value)
                if (local.isFile) return local to "case"
            }
            val template = FridaTemplates.byId(value) ?: return null
            val dirForWrite = cases.currentDir()
            if (dirForWrite != null) {
                val f = File(dirForWrite, template.fileName)
                if (!f.isFile) f.writeText(template.script)
                return f to "template"
            }
            return null
        }

        fun ensureCase(cases: CaseStore, name: String): String {
            cases.current()?.let { return it.name }
            return cases.start("Frida · $name", "reverse", null).name
        }
    }
}

private class FridaEnvTool(
    private val context: Context,
    private val shell: ShellExecutor,
    private val cases: CaseStore,
) : AgentTool {
    override val name = "frida_env"
    override val description = "检查设备 Frida 环境（ABI/CLI/服务端/进程）。"
    override val parameters = schemaObject()

    override val risk = ToolRisk.MEDIUM

    override suspend fun execute(args: JsonObject): ToolResult {
        val r = shell.exec(FridaCommands.envCheck(), asRoot = true, timeoutMs = 25_000)
        val out = (r.stdout + "\n" + r.stderr).trim()
        val hasCli = Regex("""(?m)^\s*(/.*)?/frida(-ps|-server)?\s*$""").findAll(r.stdout).any()
        val hasServerBinary = out.contains(FridaCommands.serverBase()) && !out.contains("No such file")
        val serverRunning = out.lineSequence().any { it.contains(FridaCommands.serverBase()) && !it.startsWith("ls:") && !it.contains("/data/local") }
        // 2026-11-16：frida CLI 实际装在内置 Linux（PRoot）里——Android 侧找不到时补一次 guest 探测，
        // 否则环境检查永远报「未检测到 CLI」，而 frida_run 走 Linux 侧其实能跑（真机已验证连通）。
        var linuxCli = ""
        if (!hasCli && com.mobileagent.execution.LinuxEnv.isReady(context)) {
            val g = shell.execLinux(
                "command -v frida frida-ps 2>/dev/null; frida --version 2>/dev/null | head -1",
                timeoutMs = 30_000,
            )
            if (g.stdout.isNotBlank()) linuxCli = "内置 Linux 里的 frida CLI：\n" + g.stdout.trim().take(300)
        }
        val verdict = buildString {
            appendLine("Frida 环境检查（${if (r.ok) "完成" else "命令未完全成功"}）")
            appendLine()
            appendLine(out.take(3_000))
            appendLine()
            when {
                hasServerBinary && serverRunning -> appendLine(
                    guideText(
                        "frida.guide.env_running",
                        "结论：Frida 服务端已在运行，可直接执行命令。",
                    ),
                )
                hasServerBinary -> appendLine(
                    guideText(
                        "frida.guide.env_idle",
                        "结论：服务端文件在但未运行，可尝试启动。",
                    ),
                )
                else -> appendLine(
                    guideText(
                        "frida.guide.env_no_server",
                        "结论：未发现 Frida 服务端，请先部署或检查环境。",
                    ).replace("{server}", FridaCommands.serverBase()),
                )
            }
            if (!hasCli) {
                if (linuxCli.isNotBlank()) appendLine(linuxCli)
                else appendLine(guideText("frida.guide.env_cli_missing", "提示：未检测到 frida CLI（可用电脑端）。"))
            }
        }
        cases.current()?.let {
            cases.append(CaseEvidence(System.currentTimeMillis(), "tool", "Frida 环境检查", verdict.take(600)))
        }
        return ToolResult.ok(verdict)
    }
}

private class FridaTemplateTool(private val cases: CaseStore) : AgentTool {
    override val name = "frida_template"
    override val description = "列出/落盘内置 Frida 脚本模板。"
    override val parameters = schemaObject(
        properties = mapOf(
            "template" to prop("string", "", FridaTemplates.ids()),
            "target" to prop("string", ""),
        ),
    )

    override suspend fun execute(args: JsonObject): ToolResult {
        val id = args.str("template")?.trim()
        if (id.isNullOrBlank()) {
            return ToolResult.ok("内置 Frida 模板：\n" + FridaTemplates.catalog() + "\n\n用法：frida_template template=ssl-pinning-bypass target=<包名>")
        }
        val tpl = FridaTemplates.byId(id)
            ?: return ToolResult.error("没有这个模板：$id；可用：${FridaTemplates.ids().joinToString(", ")}")
        // 2026-10-27 安全加固：脚本正文已迁到云端，未拉到时元数据在、内容为空。
        // 这里必须明确告知，而不是写一个空脚本让用户去跑（那会得到一堆莫名其妙的 frida 报错）。
        if (tpl.script.isBlank()) {
            return ToolResult.error(
                guideText(
                    "frida.guide.template_not_loaded",
                    "模板脚本未从云端加载，请联网后重试。",
                ).replace("{title}", tpl.title),
            )
        }
        if (cases.current() == null) FridaTools.ensureCase(cases, tpl.title)
        val dir = cases.currentDir()
        val file = cases.saveScript(tpl.fileName, tpl.script)
            ?: return ToolResult.error("无法写入案件目录")
        cases.append(CaseEvidence(System.currentTimeMillis(), "artifact", "Frida 模板：${tpl.title}", "id=${tpl.id}", file.absolutePath))
        val target = args.str("target")?.trim()
        val commands = buildString {
            appendLine()
            appendLine("已写入：${file.absolutePath}")
            appendLine("说明：${tpl.description}")
            if (target != null) {
                appendLine()
                appendLine("电脑端（推荐）：")
                appendLine(FridaCommands.spawn(target, file.name))
                appendLine("设备端（需 frida CLI + server）：")
                appendLine(FridaCommands.spawn(target, file.name, device = FridaCommands.deviceArg(null, null)))
            }
            appendLine()
            appendLine(guideText("frida.guide.template_tip", "提示：先改文件顶部 CONFIG 再执行。"))
        }
        return ToolResult.ok("模板 ${tpl.id} 就绪。\n" + commands)
    }
}

private class FridaCommandsTool(private val cases: CaseStore) : AgentTool {
    override val name = "frida_commands"
    override val description = "生成 Frida spawn/attach/ps/启动命令。"
    override val parameters = schemaObject(
        properties = mapOf(
            "mode" to prop("string", "", listOf("spawn", "attach", "ps", "startServer")),
            "package" to prop("string", ""),
            "process" to prop("string", ""),
            "script" to prop("string", ""),
            "device" to prop("string", "ondevice=连本机 server；usb=走 -U", listOf("pc", "ondevice", "usb")),
            "host" to prop("string", "Frida server 地址（默认 127.0.0.1）"),
            "port" to prop("integer", "Frida server 端口（默认 27042）"),
            "serverPath" to prop("string", ""),
        ),
        required = listOf("mode"),
    )

    override suspend fun execute(args: JsonObject): ToolResult {
        val mode = args.str("mode")?.trim()?.lowercase() ?: "spawn"
        val usb = args.str("device")?.trim()?.lowercase() == "usb"
        val device = if (usb) "-U" else FridaCommands.deviceArg(args.str("host"), args.int("port"))
        val scriptRef = args.str("script")
        val resolved = scriptRef?.let { raw ->
            FridaTools.resolveScript(raw, cases) ?: return ToolResult.error(
                "找不到脚本：$raw（传模板 id 或案件目录里的 .js 路径）",
            )
        }
        val cmd = when (mode) {
            "spawn" -> {
                val pkg = args.str("package")?.trim() ?: return ToolResult.error("spawn 需要 package")
                val script = resolved ?: return ToolResult.error("spawn 需要 script")
                FridaCommands.spawn(pkg, script.first.absolutePath, device = device)
            }
            "attach" -> {
                val proc = args.str("process")?.trim() ?: args.str("package")?.trim()
                ?: return ToolResult.error("attach 需要 process（或 package）")
                val script = resolved ?: return ToolResult.error("attach 需要 script")
                FridaCommands.attach(proc, script.first.absolutePath, device = device)
            }
            "ps" -> FridaCommands.ps(args.str("package"), device = device)
            "startserver" -> {
                val path = args.str("serverPath")?.trim() ?: "/data/local/tmp/" + FridaCommands.serverBase()
                FridaCommands.startServer(path)
            }
            else -> return ToolResult.error("未知 mode：$mode（spawn/attach/ps/startServer）")
        }
        val note = if (mode == "startserver") {
            guideText("frida.guide.startserver_note", "需要 root；启动后确认进程/端口。")
        } else {
            guideText("frida.guide.device_note", "设备端需 frida CLI + 服务端；电脑端只需 USB。")
        }
        return ToolResult.ok("$cmd\n\n$note")
    }
}

private class FridaRunTool(
    private val context: Context,
    private val shell: ShellExecutor,
    private val cases: CaseStore,
) : AgentTool {
    override val name = "frida_run"
    override val description = "在设备上运行 Frida 脚本并归档输出。"
    override val parameters = schemaObject(
        properties = mapOf(
            "mode" to prop("string", "", listOf("spawn", "attach")),
            "package" to prop("string", ""),
            "script" to prop("string", ""),
            "timeout_ms" to prop("integer", ""),
            "host" to prop("string", "Frida server 地址（默认 127.0.0.1）"),
            "port" to prop("integer", "Frida server 端口（默认 27042）"),
            "device" to prop("string", "usb=走 -U；默认本机 server（-H host:port）"),
        ),
        required = listOf("mode", "package", "script"),
    )

    override val risk = ToolRisk.HIGH

    override suspend fun execute(args: JsonObject): ToolResult {
        val mode = args.str("mode")?.trim()?.lowercase() ?: return ToolResult.error("缺少 mode")
        val pkg = args.str("package")?.trim() ?: return ToolResult.error("缺少 package")
        val scriptRef = args.str("script")?.trim() ?: return ToolResult.error("缺少 script")
        val timeout = (args["timeout_ms"]?.toString()?.toIntOrNull() ?: 30_000).coerceIn(5_000, 120_000)
        val usb = args.str("device")?.trim()?.lowercase() == "usb"

        // ── CLI 定位（2026-11-16 真机验证）：frida CLI 装在内置 Linux（PRoot）里，
        // Android 侧 /system/bin 没有；两侧都探，Android 有就用 Android，否则走 Linux。
        val androidCheck = shell.exec("command -v frida 2>/dev/null || echo NO_CLI", timeoutMs = 10_000)
        val androidHasCli = androidCheck.stdout.isNotBlank() && !androidCheck.stdout.contains("NO_CLI")
        var useLinux = !androidHasCli
        if (useLinux) {
            if (!LinuxEnv.isReady(context)) {
                return ToolResult.error(
                    guideText(
                        "frida.guide.run_no_cli",
                        "设备上没有 frida CLI，且内置 Linux 未安装：设置 → Linux 终端环境 下载一次（frida 工具链装在里面）。",
                    ),
                )
            }
            val probe = shell.execLinux("command -v frida-ps >/dev/null 2>&1 && echo OK || echo MISSING", timeoutMs = 30_000)
            if (!probe.stdout.contains("OK")) {
                // 版本配套（2026-11-16 真机取证）：CLI 与 server 版本不一致会报
                // `Unable to start idund`；有 server 版本就把 python 包 pin 到同版本。
                val serverVer = shell.exec(FridaCommands.serverVersionCmd(), asRoot = true, timeoutMs = 15_000)
                    .stdout.trim().takeIf { it.matches(Regex("^\\d+\\.\\d+\\.\\d+$")) }
                val install = shell.execLinux(FridaCommands.pipInstallCliCmd(serverVer), timeoutMs = 300_000)
                val recheck = shell.execLinux("command -v frida-ps >/dev/null 2>&1 && echo OK || echo MISSING", timeoutMs = 20_000)
                if (!recheck.stdout.contains("OK")) {
                    return ToolResult.error("frida CLI 安装失败（内置 Linux 需要网络）：${(install.stderr).take(300)}")
                }
            }
        }

        // ── 连本机 server 时确保它在跑（复用 /data/local/tmp 已有二进制，setsid 驻留）
        if (!usb) {
            val port = args.int("port") ?: 27042
            val ensure = shell.exec(FridaCommands.ensureServer(port), asRoot = true, timeoutMs = 20_000)
            if (!ensure.stdout.contains("LISTENING")) {
                return ToolResult.error(
                    "${FridaCommands.serverBase()} 未运行且无法自动启动（先执行 frida_deploy mode=start 或 deploy）。\n${ensure.stdout.take(200)}",
                )
            }
        }

        val device = if (usb) "-U" else FridaCommands.deviceArg(args.str("host"), args.int("port"))
        val resolved = FridaTools.resolveScript(scriptRef, cases)
            ?: return ToolResult.error("找不到脚本：$scriptRef")
        val command: String
        val r: com.mobileagent.execution.ShellExecutor.ShellResult
        if (useLinux) {
            // 脚本在宿主案件目录（/sdcard/KAI/cases 或 App 私有 → /kai），必须翻译成 guest 可见路径
            val guestScript = com.mobileagent.tools.shell.ShellTools.guestPathForExec(resolved.first.absolutePath)
                ?: return ToolResult.error(
                    "脚本路径无法映射进内置 Linux：${resolved.first.absolutePath}\n（案件目录需在共享存储或 App 私有目录内）",
                )
            command = when (mode) {
                "spawn" -> FridaCommands.spawn(pkg, guestScript, device = device)
                "attach" -> FridaCommands.attach(pkg, guestScript, device = device)
                else -> return ToolResult.error("mode 只能是 spawn/attach")
            }
            if (cases.current() == null) FridaTools.ensureCase(cases, "Frida run · $pkg")
            cases.append(CaseEvidence(System.currentTimeMillis(), "command", "frida_run(内置Linux): $mode $pkg", command))
            r = shell.execLinux(command, timeoutMs = timeout.toLong())
        } else {
            command = when (mode) {
                "spawn" -> FridaCommands.spawn(pkg, resolved.first.absolutePath, device = device)
                "attach" -> FridaCommands.attach(pkg, resolved.first.absolutePath, device = device)
                else -> return ToolResult.error("mode 只能是 spawn/attach")
            }
            if (cases.current() == null) FridaTools.ensureCase(cases, "Frida run · $pkg")
            cases.append(CaseEvidence(System.currentTimeMillis(), "command", "frida_run: $mode $pkg", command))
            r = shell.exec(command, asRoot = false, timeoutMs = timeout.toLong())
        }
        val output = (r.stdout + "\n" + r.stderr).trim()
        val saved = cases.saveText("frida-run-" + System.currentTimeMillis(), output.ifBlank { "(无输出)" })
        // 结构化事件（模板里 kai() 输出）→ hooks.jsonl，供报告/回归统计
        val events = FridaOutput.extract(output)
        val hooks = if (events.isNotEmpty()) {
            cases.saveRaw("hooks-" + System.currentTimeMillis() + ".jsonl", FridaOutput.toJsonl(events))
        } else {
            null
        }
        saved?.let {
            cases.append(CaseEvidence(System.currentTimeMillis(), "tool", "Frida 运行输出（exit=${r.exitCode}${if (r.timedOut) "，超时结束" else ""}）", output.take(600), it.absolutePath))
        }
        hooks?.let {
            cases.append(CaseEvidence(System.currentTimeMillis(), "artifact", "结构化 hook 事件", FridaOutput.summary(events), it.absolutePath))
        }
        return ToolResult.ok(
            "命令：$command\n通道：${if (useLinux) "内置 Linux（PRoot）" else "Android"}\nexit=${r.exitCode}${if (r.timedOut) "（到点自动结束，交互脚本属正常）" else ""}\n\n" +
                output.take(8_000) +
                "\n\n" + FridaOutput.summary(events) +
                (hooks?.let { "\n结构化事件已归档：${it.absolutePath}" }
                    ?: ("\n" + guideText("frida.guide.hooks_tip", "提示：用 kai() 输出 JSON 事件会自动归档。"))) +
                "\n输出已归档：${saved?.absolutePath ?: "(未保存)"}" +
                FridaOutput.knownIssueHints(output).takeIf { it.isNotBlank() }?.let { "\n\n$it" }.orEmpty(),
        )
    }
}




