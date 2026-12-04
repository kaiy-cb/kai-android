package com.mobileagent.tools.apk

import com.mobileagent.frida.FridaCommands

import android.content.Context
import com.mobileagent.cases.CaseEvidence
import com.mobileagent.cases.CaseStore
import com.mobileagent.execution.LinuxEnv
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
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 自动脱壳（2026-11-16 逆向 P0③）：内存 dump DEX 一条龙。
 *
 * 为什么：`apk_unpack_check` 只能识别壳并给文字路线，真正把加固 App 的 DEX 从内存里抠出来
 * 这一步此前没有工具（模型只能手搓 shell，弱模型基本做不成）。本工具串起完整链路：
 * 拉起目标 App → 确保 frida-server → 内置 Linux 里 frida-dexdump 按 pid dump →
 * 自动跑 [DexFixer] 修复 dex 头 → 落案件证据 → 给出下一步（jadx）指引。
 *
 * 通道事实（2026-11-16 真机验证）：frida-dexdump 装在内置 Linux（PRoot，pip 需
 * --break-system-packages）；PRoot 与 Android 同网络命名空间，-H 127.0.0.1:27042
 * 可直连 Android 侧 frida-server；案件目录经 /sdcard 绑定对 guest 可见。
 */
@Singleton
class DexDumpTool @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shell: ShellExecutor,
    private val cases: CaseStore,
) : AgentTool {

    override val name = "dex_dump"
    override val description =
        "内存 dump DEX 自动脱壳（frida-dexdump）：拉起目标 App → 连 frida → 全量 dump → 自动修复 dex 头，产物可直接交给 jadx。"
    override val parameters = schemaObject(
        properties = mapOf(
            "package" to prop("string", "目标 App 包名"),
            "pid" to prop("integer", "目标进程 pid（给了就不再拉起 App）"),
            "output" to prop("string", "输出目录（默认案件目录 dexdump-<时间戳>）"),
            "host" to prop("string", "frida server 地址（默认 127.0.0.1）"),
            "port" to prop("integer", "frida server 端口（默认 27042）"),
            "launch" to prop("boolean", "App 没在跑时自动拉起（默认 true）"),
            "fix" to prop("boolean", "dump 后自动修复 dex 头（默认 true）"),
        ),
        required = listOf("package"),
    )
    override val risk = ToolRisk.HIGH

    override suspend fun execute(args: JsonObject): ToolResult {
        val pkg = args.str("package")?.trim() ?: return ToolResult.error("缺少 package")
        val port = (args.int("port") ?: 27042).coerceIn(1, 65535)
        val host = args.str("host")?.trim().takeUnless { it.isNullOrEmpty() } ?: "127.0.0.1"
        val doLaunch = boolArg(args, "launch", true)
        val doFix = boolArg(args, "fix", true)

        // ① root：frida-server、pidof、monkey 拉起都需要
        if (!runCatching { shell.hasRoot() }.getOrDefault(false)) {
            return ToolResult.error("需要 root：脱壳要起 ${FridaCommands.serverBase()} 并操作目标进程。")
        }

        // ② 内置 Linux + frida-dexdump（缺则自动装；PEP 668 必须带 --break-system-packages）
        if (!LinuxEnv.isReady(context)) {
            return ToolResult.error("内置 Linux 未安装：设置 → Linux 终端环境 下载一次（frida-dexdump 装在里面）。")
        }
        val probe = shell.execLinux("command -v frida-dexdump >/dev/null 2>&1 && echo OK || echo MISSING", timeoutMs = 30_000)
        if (!probe.stdout.contains("OK")) {
            // 版本配套（2026-11-16 真机取证）：python frida 包与 server 版本不一致会报
            // `Unable to start idund`；有 server 版本就 pin 同版本（pip resolver 自动选兼容的 dexdump）。
            val serverVer = shell.exec(com.mobileagent.frida.FridaCommands.serverVersionCmd(), asRoot = true, timeoutMs = 15_000)
                .stdout.trim().takeIf { it.matches(Regex("^\\d+\\.\\d+\\.\\d+$")) }
            val install = shell.execLinux(DexDumpSpec.installCmd(serverVer), timeoutMs = 300_000)
            val recheck = shell.execLinux("command -v frida-dexdump >/dev/null 2>&1 && echo OK || echo MISSING", timeoutMs = 20_000)
            if (!recheck.stdout.contains("OK")) {
                return ToolResult.error("frida-dexdump 安装失败（内置 Linux 需要网络）：${install.stderr.take(300)}")
            }
        }

        // ③ 目标进程 pid：显式 pid > pidof；没在跑且允许就 monkey 拉起
        var pid = args.int("pid")
        if (pid == null || pid <= 0) {
            pid = shell.exec(DexDumpSpec.pidQuery(pkg), asRoot = true, timeoutMs = 10_000)
                .stdout.trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull()
        }
        if ((pid == null || pid <= 0) && doLaunch) {
            shell.exec(DexDumpSpec.launchCmd(pkg), asRoot = true, timeoutMs = 30_000)
            // 加固 App 启动要时间（壳先跑起来才有 dex 可 dump），等它稳定
            Thread.sleep(4_000)
            pid = shell.exec(DexDumpSpec.pidQuery(pkg), asRoot = true, timeoutMs = 10_000)
                .stdout.trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull()
        }
        if (pid == null || pid <= 0) {
            return ToolResult.error("目标 App 没在运行且拉起失败：$pkg（可先手动打开 App，或传 pid=已有进程）")
        }

        // ④ 确保 frida-server 在跑（复用本机已有二进制；setsid 驻留）
        val ensure = shell.exec(FridaCommands.ensureServer(port), asRoot = true, timeoutMs = 20_000)
        if (!ensure.stdout.contains("LISTENING")) {
            return ToolResult.error("${FridaCommands.serverBase()} 未运行且无法自动启动（先执行 frida_deploy mode=start 或 deploy）。\n${ensure.stdout.take(200)}")
        }

        // ⑤ 输出目录（宿主侧案件目录 → guest 路径）
        if (cases.current() == null) cases.start("脱壳 · $pkg", "reverse", pkg)
        val outDir = args.str("output")?.trim()?.takeUnless { it.isEmpty() }
            ?.let { File(it) }
            ?: File(cases.currentDir() ?: File(context.filesDir, "cases"), "dexdump-${System.currentTimeMillis()}")
        if (!outDir.exists() && !outDir.mkdirs()) {
            return ToolResult.error("无法创建输出目录：${outDir.absolutePath}")
        }
        val guestOut = ShellTools.guestPathForExec(outDir.absolutePath)
            ?: return ToolResult.error(
                "输出目录无法映射进内置 Linux：${outDir.absolutePath}\n（请把 output 放在 /sdcard 共享存储下）",
            )

        // ⑥ dump（attach 模式：对已运行进程全量扫内存中的 dex）
        val dumpCmd = DexDumpSpec.dumpCmd(pid, guestOut, host, port)
        cases.append(CaseEvidence(System.currentTimeMillis(), "command", "dex_dump: $pkg pid=$pid", dumpCmd))
        val dump = shell.execLinux(dumpCmd, timeoutMs = 300_000)
        if (!dump.ok) {
            return ToolResult.error(
                "frida-dexdump 执行失败（exit=${dump.exitCode}）：${(dump.stdout + "\n" + dump.stderr).trim().take(600)}",
            )
        }

        // ⑦ 宿主侧收产物：列 dex 文件 + 可选修头
        val dexFiles = outDir.listFiles { f -> f.isFile && f.name.endsWith(".dex") }?.sortedByDescending { it.length() } ?: emptyList()
        if (dexFiles.isEmpty()) {
            return ToolResult.error(
                "dump 命令成功但没有产物（目标可能没跑起来/壳还没解压 dex，等 App 完全启动后重试）。\n${dump.stdout.trim().take(400)}",
            )
        }
        val totalBytes = dexFiles.sumOf { it.length() }
        var fixLine = ""
        if (doFix) {
            val fix = DexFixer.fixDirectory(outDir)
            fixLine = "\ndex 头修复：${fix.describe()}"
        }
        val sb = StringBuilder()
        sb.appendLine("脱壳完成：$pkg（pid=$pid）")
        sb.appendLine("产物 ${dexFiles.size} 个 dex、共 ${totalBytes / 1024} KB → ${outDir.absolutePath}")
        dexFiles.take(8).forEach { sb.appendLine("  ${it.name}  ${it.length() / 1024} KB") }
        if (dexFiles.size > 8) sb.appendLine("  …其余 ${dexFiles.size - 8} 个省略")
        sb.appendLine(fixLine.trim())
        sb.appendLine()
        sb.appendLine("下一步：run_shell env=linux 执行 jadx -d <输出目录> 反编译；或 linux_toolchain 先装 jadx。")
        cases.append(
            CaseEvidence(
                System.currentTimeMillis(), "artifact", "脱壳产物（${dexFiles.size} dex / ${totalBytes / 1024} KB）",
                dump.stdout.trim().take(400), outDir.absolutePath,
            ),
        )
        return ToolResult.ok(sb.toString().trim())
    }

    private fun boolArg(args: JsonObject, key: String, default: Boolean): Boolean {
        val raw = args[key] ?: return default
        return runCatching { raw.jsonPrimitive.content }.getOrNull()?.toBooleanStrictOrNull() ?: default
    }
}

/** 纯命令构造（可单测）：与工具执行一一对应，模型不手拼。 */
object DexDumpSpec {

    fun quote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /** 查目标进程 pid（root）。 */
    fun pidQuery(pkg: String): String = "pidof $pkg"

    /** 拉起 App（monkey 方式不用猜 launcher activity 名）。 */
    fun launchCmd(pkg: String): String = "monkey -p $pkg -c android.intent.category.LAUNCHER 1"

    /**
     * 安装 frida-dexdump（Ubuntu 24.04 PEP 668：必须 --break-system-packages，真机取证 2026-11-16）。
     * 有 server 版本时把 python frida 包 pin 到同版本（CLI↔server 不配套会报 idund 错误）。
     */
    fun installCmd(serverVersion: String? = null): String =
        if (!serverVersion.isNullOrBlank()) {
            "pip3 install --no-cache-dir -q --break-system-packages \"frida==$serverVersion\" frida-dexdump"
        } else {
            "pip3 install --no-cache-dir -q --break-system-packages frida-dexdump"
        }

    /** dump 命令：-H 连本机 frida-server、-p 按 pid attach、-o 输出目录。 */
    fun dumpCmd(pid: Int, guestOut: String, host: String, port: Int): String =
        "frida-dexdump -H $host:${port.coerceIn(1, 65535)} -p $pid -o ${quote(guestOut)}"
}
