package com.mobileagent.tools.web

import android.content.Context
import com.mobileagent.cases.CaseEvidence
import com.mobileagent.cases.CaseStore
import com.mobileagent.execution.LinuxEnv
import com.mobileagent.execution.ShellExecutor
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonObject

/** 复审 P1-1：宿主路径 → 内置 Linux guest 可见路径（复用 ShellTools 的映射规则，映射不了返回 null）。 */
private fun guestForExec(host: String): String? =
    com.mobileagent.tools.shell.ShellTools.guestPathForExec(host)

/** 抓包命令构造（纯逻辑，可单测）。 */
object CaptureCommands {
    fun quote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    fun start(listenPort: Int, confdir: String, logFile: String): String =
        "nohup mitmdump --listen-port $listenPort --set confdir=" + quote(confdir) +
            " > " + quote(logFile) + " 2>&1 & echo started"

    fun stop(): String = "pkill -f mitmdump 2>/dev/null; echo stopped"

    fun exportHar(flowFile: String, outHar: String): String =
        "mitmdump -nr " + quote(flowFile) + " --set hardump=" + quote(outHar) + "; ls -l " + quote(outHar)

    fun setProxy(hostPort: String): String = "settings put global http_proxy $hostPort"

    fun clearProxy(): String = "settings put global http_proxy :0"
}

/**
 * 抓包工作台（用户点名项）：mitmproxy 检测/启动/停止、系统代理切换、HAR 导出。
 *
 * 说明：证书要装到系统信任区（Android 14+ 需 Magisk 模块或 root 手动放 /system/etc/security/cacerts）；
 * 工具会给出证书路径与操作步骤，不自动改系统分区（避免把手机搞坏）。
 */
@Singleton
class CaptureTools @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shell: ShellExecutor,
    private val cases: CaseStore,
) {

    fun all(): List<AgentTool> = listOf(CaptureWorkbenchTool(context, shell, cases))
}

private class CaptureWorkbenchTool(
    private val context: Context,
    private val shell: ShellExecutor,
    private val cases: CaseStore,
) : AgentTool {
    override val name = "capture_workbench"
    override val description = "mitmproxy 抓包工作台（启动/停止/HAR）。"
    override val parameters = schemaObject(
        properties = mapOf(
            "mode" to prop("string", "", listOf("check", "start", "stop", "export")),
            "port" to prop("integer", ""),
            "flowFile" to prop("string", ""),
        ),
        required = listOf("mode"),
    )

    override val risk = ToolRisk.HIGH

    override suspend fun execute(args: JsonObject): ToolResult {
        val mode = args.str("mode")?.trim()?.lowercase() ?: "check"
        val port = (args["port"]?.toString()?.toIntOrNull() ?: 8080).coerceIn(1024, 65535)
        if (!LinuxEnv.isReady(context)) {
            return ToolResult.error("内置 Linux 未安装：设置 → Linux 终端环境下载一次（mitmproxy 装在里面）。")
        }
        val dir = cases.currentDir()?.let { File(it, "capture").apply { mkdirs() } }
            ?: File(cases.root(), "capture-tmp").apply { mkdirs() }
        val confdirHost = File(dir, "mitm").apply { mkdirs() }.absolutePath
        val logFileHost = File(dir, "mitmdump.log").absolutePath
        // 复审 P1-1：这些目录是宿主 `/storage/emulated/0/...`，内置 Linux（PRoot guest）里不可见，
        // 必须翻译成 /sdcard/... 才能让 mitmdump 的 confdir/日志真正写进去；映射不了就明确报错。
        val confdir = guestForExec(confdirHost)
        val logFile = guestForExec(logFileHost)
        if (confdir == null || logFile == null) {
            return ToolResult.error(
                "抓包目录无法映射进内置 Linux（宿主路径在 guest 里不可见）：$confdirHost\n" +
                    "请确认「所有文件访问」权限已授予（案件目录在 /sdcard/KAI/cases 下）。",
            )
        }
        when (mode) {
            "check" -> {
                val r = shell.execLinux(
                    "command -v mitmdump mitmproxy ecapture tcpdump 2>/dev/null; echo ---; " +
                        "ls ~/.mitmproxy 2>/dev/null | head; echo ---; mitmdump --version 2>/dev/null | head -1",
                    timeoutMs = 30_000,
                )
                val proxy = shell.exec("settings get global http_proxy", asRoot = true, timeoutMs = 10_000).stdout.trim()
                return ToolResult.ok(
                    "mitmproxy/eCapture 检查：\n${r.stdout.trim().ifBlank { "(未安装 mitmproxy)" }}\n\n" +
                        "系统代理：${proxy.ifBlank { "未设置" }}\n证书目录：$confdir\n\n" +
                        "安装：在 KAI 里说「linux_toolchain 装工具」或 run_shell env=linux 执行 pip3 install mitmproxy；\n" +
                        "证书：${confdir}/mitmproxy-ca-cert.cer（Android 14+ 需 root 放到 /system/etc/security/cacerts，或 Magisk 模块）。",
                )
            }
            "start" -> {
                val install = shell.execLinux("command -v mitmdump >/dev/null || pip3 install -q --break-system-packages mitmproxy", timeoutMs = 300_000)
                if (!install.ok) return ToolResult.error("mitmproxy 安装失败：${install.summary()}")
                val r = shell.execLinux(CaptureCommands.start(port, confdir, logFile), timeoutMs = 60_000)
                // 审计 P0：nohup & 恒 exit 0，必须确认进程真的在跑才能设代理（否则全机断网）
                val running = shell.execLinux("pgrep -f mitmdump >/dev/null 2>&1 && echo RUNNING || echo DOWN", timeoutMs = 10_000)
                if (!running.stdout.contains("RUNNING")) {
                    return ToolResult.error(
                        "mitmdump 没有真正启动（不会设置系统代理，避免断网）。\n" +
                            (r.stdout + r.stderr).trim().take(800) + "\n日志：$logFile",
                    )
                }
                // 记住旧代理，stop 时恢复（防"关掉后手机没网"）
                val prefs = context.getSharedPreferences("capture_state", Context.MODE_PRIVATE)
                val oldProxy = shell.exec("settings get global http_proxy", asRoot = true, timeoutMs = 10_000).stdout.trim()
                prefs.edit().putString("old_proxy", oldProxy).apply()
                val proxy = shell.exec(CaptureCommands.setProxy("127.0.0.1:$port"), asRoot = true, timeoutMs = 10_000)
                cases.append(CaseEvidence(System.currentTimeMillis(), "tool", "抓包启动", "port=$port proxy=${proxy.exitCode}", logFile))
                return ToolResult.ok(
                    "mitmdump 已启动（端口 $port）\n系统代理：${if (proxy.ok) "已设置 127.0.0.1:$port" else "设置失败：${proxy.stderr}"}\n" +
                        "日志：$logFile\n证书：$confdir/mitmproxy-ca-cert.cer\n" +
                        "停止：capture_workbench mode=stop（会恢复原代理）\n" +
                        "注意：Android 14+ 装系统证书需要 root 手动放 /system/etc/security/cacerts（或用 Magisk 模块），本工具不改系统分区。\n" +
                        "⚠️ 如果任务异常中断导致没网：说「停止抓包」即可恢复代理。\n" +
                        (r.stdout + r.stderr).trim().take(300),
                )
            }
            "stop" -> {
                val r = shell.execLinux(CaptureCommands.stop(), timeoutMs = 20_000)
                val prefs = context.getSharedPreferences("capture_state", Context.MODE_PRIVATE)
                val old = prefs.getString("old_proxy", null)
                val restoreCmd = if (old.isNullOrBlank() || old == "null" || old == ":0") {
                    CaptureCommands.clearProxy()
                } else {
                    CaptureCommands.setProxy(old)
                }
                val proxy = shell.exec(restoreCmd, asRoot = true, timeoutMs = 10_000)
                prefs.edit().remove("old_proxy").apply()
                return ToolResult.ok(
                    "mitmdump 停止：${r.exitCode}\n" +
                        "系统代理已恢复：${if (proxy.ok) (old?.takeIf { it.isNotBlank() } ?: "已清除") else "恢复失败：${proxy.stderr}"}\n" +
                        "如果 App 里还配了 Wi-Fi 代理，记得在设置里改回来。",
                )
            }
            "export" -> {
                val flowHost = args.str("flowFile")?.trim()
                    ?: return ToolResult.error("export 需要 flowFile（mitmdump 保存的 flows 文件路径）")
                if (!File(flowHost).isFile) return ToolResult.error("flowFile 不存在：$flowHost")
                val flow = guestForExec(flowHost)
                    ?: return ToolResult.error(
                        "flowFile 在宿主可见但无法映射进内置 Linux：$flowHost（请放到 /sdcard 或 /data/local/tmp 下再试）",
                    )
                val outHost = File(dir, "capture-" + System.currentTimeMillis() + ".har").absolutePath
                val out = guestForExec(outHost)
                    ?: return ToolResult.error("输出目录无法映射进内置 Linux：$outHost（请确认 /sdcard 可写）")
                val r = shell.execLinux(CaptureCommands.exportHar(flow, out), timeoutMs = 180_000)
                val ok = File(outHost).isFile
                cases.current()?.let {
                    if (ok) cases.append(CaseEvidence(System.currentTimeMillis(), "artifact", "抓包 HAR 导出", "flow=$flowHost", outHost))
                }
                return if (!ok) ToolResult.error("HAR 导出失败：${(r.stdout + r.stderr).take(800)}")
                else ToolResult.ok("HAR 已导出：$outHost\n${r.stdout.trim().take(500)}")
            }
            else -> return ToolResult.error("mode 只能是 check/start/stop/export")
        }
    }
}
