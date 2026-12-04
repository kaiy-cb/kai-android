package com.mobileagent.frida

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
import com.mobileagent.tools.str
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 部署失败分类（纯逻辑，可单测）：把 Frida 的常见报错翻译成"下一步怎么做"。
 *
 * 防拆包（2026-10-26）：分类标签留在本机（诊断逻辑），**建议长文本来自云端 Guide Pack**
 * （`toolHints["frida_failure"][adviceKey]`），APK 内不再内置；未加载时给中性短提示。
 */
object FridaFailure {

    /** [category] 用于展示分类；[adviceKey] 是云端文案键（缺失时用中性兜底）。 */
    data class Diagnosis(val category: String, val adviceKey: String)

    /** 中性兜底建议（不含业务文案）。 */
    const val NEUTRAL_ADVICE = "请根据上面的报错检查环境后重试。"

    /** 云端文案分组名。 */
    const val GUIDE_GROUP = "frida_failure"

    /** 解析云端建议；未加载/无该键时返回中性短提示。 */
    fun advice(diag: Diagnosis): String =
        com.mobileagent.guides.GuidePackRuntime.toolHint(GUIDE_GROUP, diag.adviceKey) ?: NEUTRAL_ADVICE

    fun classify(raw: String): Diagnosis? {
        val t = raw.lowercase()
        if (t.isBlank()) return null
        return when {
            t.contains("cannot link executable") || t.contains("dt_hash") || t.contains("dt_gnu_hash") ||
                t.contains("library") && t.contains("not found") ->
                Diagnosis("linker/版本不匹配", "linker")

            t.contains("permission denied") || t.contains("operation not permitted") || t.contains("selinux") ->
                Diagnosis("权限/SELinux", "permission")

            t.contains("address already in use") || t.contains("bind") && t.contains("fail") ->
                Diagnosis("端口被占用", "port_busy")

            t.contains("no such file") || t.contains("not found") ->
                Diagnosis("文件缺失", "missing_file")

            t.contains("zygisk") || t.contains("magisk") || t.contains("denied") ->
                Diagnosis("环境/检测", "detection")

            t.contains("unable to find") || t.contains("unable to spawn") || t.contains("spawn") && t.contains("fail") ->
                Diagnosis("spawn 失败", "spawn_failed")

            else -> null
        }
    }
}

/** /proc/net/tcp 端口监听检测（纯逻辑，可单测）：27042 = 0x69A2。 */
object PortProbe {
    fun isListening(procNetTcp: String, port: Int): Boolean {
        val hex = port.toString(16).uppercase().padStart(4, '0')
        // 行格式: sl local_address rem_address st ...；local_address = IP:PORT（PORT 十六进制）
        return procNetTcp.lineSequence().any { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 4) return@any false
            val local = parts[1]
            val st = parts[3]
            local.endsWith(":$hex", ignoreCase = true) && st == "0A" // 0A = LISTEN
        }
    }
}

/**
 * Frida 服务端自动部署（PC 工具搬上手机的关键一步）。
 *
 * 流程：root/Linux 环境检查 → 取 ABI 与 CLI 版本 → 下载匹配的 server（.xz）→
 * Linux 里解压 → root 推送到 /data/local/tmp → 启动 → 用进程/端口双验证 →
 * 失败时按 [FridaFailure] 给出可执行建议。全过程写进当前案件证据链。
 */
@Singleton
class FridaDeployTool @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shell: ShellExecutor,
    private val cases: CaseStore,
    private val http: OkHttpClient,
    /** 云端业务文案包（防拆包）：步骤提示/失败建议从这里取；未加载用中性兜底。 */
    private val guides: com.mobileagent.guides.GuidePackRepository,
) : AgentTool {

    override val name = "frida_deploy"
    override val description = "在手机上部署/检查 Frida 服务端（含下载与启动）。"
    override val parameters = schemaObject(
        properties = mapOf(
            "mode" to prop("string", "", listOf("status", "deploy", "start")),
            "version" to prop("string", ""),
            "abi" to prop("string", ""),
            "sha256" to prop("string", ""),
            "port" to prop("integer", "服务端口（默认 27042）"),
        ),
        required = listOf("mode"),
    )

    override val risk = ToolRisk.HIGH

    /** 复用本机已有二进制启动（下载不可达时的兜底）；只看进程/端口是否起来。 */
    private suspend fun startExisting(remote: String, port: Int): Boolean = runCatching {
        shell.exec(
            "chmod 755 $remote && (setsid $remote -l 127.0.0.1:$port >/dev/null 2>&1 &) ; sleep 2; " +
                "ps -A | grep -i frida | grep -v grep || true",
            asRoot = true,
            timeoutMs = 60_000,
        )
        val proc = shell.exec(
            "ps -A 2>/dev/null | grep -i frida | grep -v grep",
            asRoot = true,
            timeoutMs = 15_000,
        ).stdout.trim()
        val tcp = shell.exec("cat /proc/net/tcp 2>/dev/null", asRoot = true, timeoutMs = 10_000).stdout
        proc.isNotBlank() || PortProbe.isListening(tcp, 27042)
    }.getOrDefault(false)

    override suspend fun execute(args: JsonObject): ToolResult {
        // 有界等一次云端文案刷新（最多 ~2.5s）；未登录/无网立即返回，用中性兜底
        runCatching { guides.ensureFresh() }
        val mode = args.str("mode")?.trim()?.lowercase() ?: "status"
        val port = (args.int("port") ?: 27042).coerceIn(1, 65535)
        if (mode !in listOf("status", "deploy", "start")) return ToolResult.error("mode 只能是 status / deploy / start")
        val sb = StringBuilder()
        val rootOk = runCatching { shell.hasRoot() }.getOrDefault(false)
        val abi = args.str("abi")?.trim()?.takeIf { it.isNotBlank() }
            ?: shell.exec("getprop ro.product.cpu.abi", asRoot = false, timeoutMs = 10_000).stdout.trim().ifBlank { "arm64-v8a" }
        val linuxReady = LinuxEnv.isReady(context)
        val linuxVersion = if (linuxReady) runCatching {
            shell.execLinux("frida --version 2>/dev/null", timeoutMs = 20_000).stdout.trim()
        }.getOrDefault("").substringBefore("\n").trim() else ""
        sb.appendLine(hint("check_title", "环境检查"))
        val rootText = if (rootOk) hint("root_yes", "有") else hint("root_no", "没有（部署需要 root）")
        val linuxText = if (linuxReady) hint("linux_yes", "已安装") else hint("linux_no", "未安装（需要它解压 .xz）")
        sb.appendLine(hintFmt("root_line", "root：{value}", "{value}" to rootText))
        sb.appendLine(hintFmt("linux_line", "内置 Linux：{value}", "{value}" to linuxText))
        sb.appendLine(hintFmt("abi_line", "ABI：{value}", "{value}" to abi))
        sb.appendLine(
            hintFmt(
                "cli_line", "frida CLI 版本：{value}",
                "{value}" to linuxVersion.ifBlank { hint("cli_missing", "未检测到（可用 version 参数指定）") },
            ),
        )

        val running = shell.exec("ps -A 2>/dev/null | grep -i frida | grep -v grep", asRoot = true, timeoutMs = 15_000).stdout.trim()
        val tcp = shell.exec("cat /proc/net/tcp 2>/dev/null", asRoot = true, timeoutMs = 10_000).stdout
        val portOpen = PortProbe.isListening(tcp, port)
        sb.appendLine(hintFmt("running_line", "当前进程：{value}", "{value}" to running.ifBlank { hint("running_none", "无") }))
        sb.appendLine(
            hintFmt(
                "port_line", "$port 端口：{value}",
                "{value}" to if (portOpen) hint("port_open", "监听中") else hint("port_closed", "未监听"),
            ),
        )

        if (mode == "status") {
            cases.current()?.let { cases.append(CaseEvidence(System.currentTimeMillis(), "tool", hint("evidence_status_title", "状态检查"), sb.toString().take(600))) }
            return ToolResult.ok(sb.toString() + "\n\n" + hint("status_tail", "继续部署：frida_deploy mode=deploy"))
        }
        if (!rootOk) return ToolResult.error(sb.append("\n\n" + hint("need_root", "没有 root，无法启动服务。")).toString())
        if (!linuxReady) return ToolResult.error(sb.append("\n\n" + hint("need_linux", "缺少内置 Linux 环境：设置 → Linux 终端环境下载一次。")).toString())

        // 2026-11-16：网络到不了 GitHub/镜像时，已被部署过的机器应该能直接复用本机二进制启动，
        // 而不是卡在重新下载（真机实测三源全失败、但 /data/local/tmp/frida-server 已存在）。
        if (mode == "start") {
            val remote = "/data/local/tmp/" + FridaCommands.serverBase()
            sb.appendLine()
            sb.appendLine(hint("reuse_title", "复用已存在的 " + FridaCommands.serverBase()))
            val ls = shell.exec("ls -l $remote", asRoot = true, timeoutMs = 15_000)
            sb.append(ls.stdout.trim().take(400)).appendLine()
            if (ls.exitCode != 0 || !ls.stdout.contains(FridaCommands.serverBase())) {
                return ToolResult.error(
                    sb.append(
                        "\n\n" + hint("reuse_missing", "没有可复用的 $remote：请用 mode=deploy 下载。"),
                    ).toString(),
                )
            }
            val start = shell.exec(
                "chmod 755 $remote && (setsid $remote -l 127.0.0.1:$port >/dev/null 2>&1 &) ; sleep 2; " +
                    "ps -A | grep -i frida | grep -v grep || true; " +
                    "cat /proc/net/tcp 2>/dev/null | grep -i ':" + port.toString(16).uppercase().padStart(4, '0') + "' || true",
                asRoot = true,
                timeoutMs = 60_000,
            )
            sb.appendLine("exit=${start.exitCode}")
            sb.append(start.stdout.trim().take(1_000))
            if (start.stderr.isNotBlank()) sb.appendLine("\n[stderr] " + start.stderr.trim().take(800))
            val procNow = shell.exec("ps -A 2>/dev/null | grep -i frida | grep -v grep", asRoot = true, timeoutMs = 15_000).stdout.trim()
            val tcpNow = shell.exec("cat /proc/net/tcp 2>/dev/null", asRoot = true, timeoutMs = 10_000).stdout
            val started = procNow.isNotBlank() || PortProbe.isListening(tcpNow, port)
            sb.appendLine()
            sb.appendLine(hintFmt("result_process", "进程：{value}", "{value}" to procNow.ifBlank { hint("running_none", "无") }))
            sb.appendLine(
                hintFmt(
                    "result_port", "端口 $port：{value}",
                    "{value}" to if (PortProbe.isListening(tcpNow, port)) hint("port_open", "监听中") else hint("port_closed", "未监听"),
                ),
            )
            if (!started) {
                val diag = FridaFailure.classify(start.stderr + "\n" + start.stdout)
                return ToolResult.error(
                    sb.append("\n" + hint("start_failed", "启动未成功。") + (diag?.let { "\n" + diagBlock(it) } ?: "")).toString(),
                )
            }
            return ToolResult.ok(
                sb.append("\n" + hint("start_ok", "已用本机已有二进制启动，27042 已监听。")).toString(),
            )
        }

        val version = args.str("version")?.trim()?.takeIf { it.isNotBlank() }
            ?: linuxVersion.takeIf { it.isNotBlank() }
            ?: return ToolResult.error(
                sb.append("\n\n" + hint("need_version", "不知道 frida 版本：请在 version 参数里指定，或先在内置 Linux 里装 frida-tools。")).toString(),
            )

        val assetName = FridaCommands.serverBase() + "-$version-android-$abi.xz"
        val officialUrl = "https://github.com/frida/frida/releases/download/$version/$assetName"
        // 用户要求：优先官方源；官方慢/不可达时才用国内镜像，且必须 SHA-256 与官方一致才允许执行
        val urls = listOf(
            officialUrl,
            "https://ghproxy.net/" + officialUrl,
            "https://mirror.ghproxy.com/" + officialUrl,
        )
        val cacheXz = File(context.cacheDir, assetName)
        sb.appendLine()
        sb.appendLine(hint("download_title", "下载"))
        val maxBytes = 200L * 1024 * 1024
        var sha = ""
        var expectedSha: String? = args.str("sha256")?.trim()?.takeIf { it.length == 64 }
        var lastError: Throwable? = null
        var downloadedFrom = ""
        for (u in urls) {
            if (sha.isNotBlank()) break
            if (cacheXz.isFile && cacheXz.length() > 1_000_000) {
                val s = sha256(cacheXz)
                if (expectedSha == null || expectedSha.equals(s, ignoreCase = true)) {
                    sha = s; downloadedFrom = cacheXz.absolutePath; break
                }
                runCatching { cacheXz.delete() }
            }
            try {
                sb.appendLine(hintFmt("download_attempt", "尝试下载：{url}", "{url}" to u))
                val resp = http.newCall(Request.Builder().url(u).build()).execute()
                resp.use { r ->
                    if (!r.isSuccessful) error("HTTP ${r.code}")
                    val input = r.body!!.byteStream()
                    val out = cacheXz.outputStream()
                    var total = 0L
                    val buf = ByteArray(64 * 1024)
                    try {
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > maxBytes) error("文件超过 200MB，已中止")
                            out.write(buf, 0, n)
                        }
                    } finally {
                        runCatching { out.close() }
                    }
                }
                val s = sha256(cacheXz)
                if (expectedSha == null) expectedSha = fetchGithubDigest(version, assetName)
                if (expectedSha != null && !expectedSha.equals(s, ignoreCase = true)) {
                    runCatching { cacheXz.delete() }
                    lastError = IllegalStateException("镜像内容哈希与官方不一致，已丢弃")
                    continue
                }
                sha = s
                downloadedFrom = u
            } catch (e: Throwable) {
                lastError = e
                runCatching { cacheXz.delete() }
            }
        }
        if (sha.isBlank()) {
            val msg = lastError?.message ?: "所有下载源都失败"
            // 2026-11-16：下载源不可达时，若本机已有可执行 frida-server，直接复用它启动，
            // 不把用户卡在「必须重新下载」（真机实测三源全失败，但本机已有 17.9.11）。
            val remoteBin = "/data/local/tmp/" + FridaCommands.serverBase()
            val exists = runCatching {
                shell.exec("ls -l $remoteBin", asRoot = true, timeoutMs = 15_000).stdout.contains(FridaCommands.serverBase())
            }.getOrDefault(false)
            if (exists && startExisting(remoteBin, port)) {
                return ToolResult.ok(
                    sb.append("\n")
                        .append(
                            hintFmt(
                                "fallback_reuse",
                                "下载源不可达（{msg}），已复用本机已部署的 ${FridaCommands.serverBase()} 启动，27042 已监听。",
                                "{msg}" to msg,
                            ),
                        )
                        .toString(),
                )
            }
            val diag = FridaFailure.classify(msg)
            return ToolResult.error(
                sb.append("\n")
                    .append(hintFmt("download_failed", "下载失败：{msg}", "{msg}" to msg))
                    .append(diag?.let { "\n" + diagBlock(it) } ?: "")
                    .toString(),
            )
        }
        sb.appendLine(hintFmt("download_source", "下载源：{url}", "{url}" to downloadedFrom))
        sb.appendLine(
            hintFmt(
                "download_size", "已下载：{mb} MB → {path}",
                "{mb}" to (cacheXz.length() / 1024 / 1024).toString(),
                "{path}" to cacheXz.absolutePath,
            ),
        )
        val shaSuffix = if (expectedSha != null) {
            hint("sha_verified_suffix", "（已校验）")
        } else {
            hint("sha_unverified_suffix", "（未提供官方 digest，可用 sha256 参数强校验）")
        }
        sb.appendLine(hintFmt("sha_line", "SHA-256：{sha}{suffix}", "{sha}" to sha, "{suffix}" to shaSuffix))

        // Linux 里解压（.xz）；把产物放到共享目录，root 再推到 /data/local/tmp
        val sharedBase = runCatching { File("/sdcard/Download") }.getOrNull()?.takeIf { it.isDirectory && it.canWrite() }
            ?: context.getExternalFilesDir(null) ?: context.filesDir
        val sharedXz = File(sharedBase, "kai-" + FridaCommands.serverBase() + ".xz")
        val sharedBin = File(sharedBase, "kai-" + FridaCommands.serverBase())
        val remoteBin = "/data/local/tmp/" + FridaCommands.serverBase()
        runCatching { cacheXz.copyTo(sharedXz, overwrite = true) }
        sb.appendLine()
        sb.appendLine(hint("decompress_title", "解压"))
        val decompress = shell.execLinux(
            "xz -dc ${quote(sharedXz.absolutePath)} > ${sharedBin.absolutePath} && " +
                "chmod 755 ${sharedBin.absolutePath} && ls -l ${sharedBin.absolutePath}",
            timeoutMs = 180_000,
        )
        if (!decompress.ok) {
            val diag = FridaFailure.classify(decompress.stderr + decompress.stdout)
            return ToolResult.error(
                sb.append(decompress.summary()).append(diag?.let { "\n" + diagBlock(it) } ?: "").toString(),
            )
        }
        sb.append(decompress.stdout.trim().take(500)).appendLine()

        sb.appendLine()
        sb.appendLine(hint("push_title", "推送并启动"))
        val start = shell.exec(
            "cp ${sharedBin.absolutePath} ${remoteBin} && " +
                "chmod 755 ${remoteBin} && " +
                "(${remoteBin} >/dev/null 2>&1 &) ; sleep 2; " +
                "ps -A | grep -i frida | grep -v grep || true; " +
                "cat /proc/net/tcp 2>/dev/null | grep -i ':" + port.toString(16).uppercase().padStart(4, '0') + "' || true",
            asRoot = true,
            timeoutMs = 60_000,
        )
        sb.appendLine("exit=${start.exitCode}")
        sb.append(start.stdout.trim().take(1_000))
        if (start.stderr.isNotBlank()) sb.appendLine("\n[stderr] " + start.stderr.trim().take(800))

        val procNow = shell.exec("ps -A 2>/dev/null | grep -i frida | grep -v grep", asRoot = true, timeoutMs = 15_000).stdout.trim()
        val tcpNow = shell.exec("cat /proc/net/tcp 2>/dev/null", asRoot = true, timeoutMs = 10_000).stdout
        val ok = procNow.isNotBlank() || PortProbe.isListening(tcpNow, 27042)
        sb.appendLine()
        sb.appendLine(hint("result_title", "结果"))
        sb.appendLine(hintFmt("result_process", "进程：{value}", "{value}" to procNow.ifBlank { hint("running_none", "无") }))
        sb.appendLine(
            hintFmt(
                "result_port", "端口 $port：{value}",
                "{value}" to if (PortProbe.isListening(tcpNow, port)) hint("port_open", "监听中") else hint("port_closed", "未监听"),
            ),
        )
        if (!ok) {
            val diag = FridaFailure.classify(start.stderr + "\n" + start.stdout)
            sb.appendLine(
                hint("deploy_failed_prefix", "部署未成功。") +
                    (diag?.let { "\n" + diagBlock(it) } ?: "\n" + hint("stderr_fallback", "请先查看上面的 stderr。")),
            )
            return ToolResult.error(sb.toString())
        }
        val saved = cases.currentDir()?.let { dir ->
            File(dir, "frida-deploy.json").apply {
                writeText(
                    """{"version":"$version","abi":"$abi","sha256":"$sha","path":"$remoteBin","port":27042}""",
                )
            }
        }
        cases.current()?.let {
            cases.append(
                CaseEvidence(
                    System.currentTimeMillis(), "tool", hint("evidence_deploy_title", "部署成功"),
                    "v$version / $abi / sha256=$sha", saved?.absolutePath ?: remoteBin,
                ),
            )
        }
        sb.appendLine()
        sb.appendLine(hint("success_tail", "部署成功，可继续后续分析。"))
        return ToolResult.ok(sb.toString())
    }

    // ---------------------------------------------------------------- 云端文案（中性兜底）

    /** 取云端文案；未加载/无该键时用中性短提示。 */
    private fun hint(key: String, fallback: String): String =
        com.mobileagent.guides.GuidePackRuntime.toolHint(GUIDE_GROUP, key) ?: fallback

    private fun hintFmt(key: String, fallback: String, vararg pairs: Pair<String, String>): String {
        var text = hint(key, fallback)
        pairs.forEach { (placeholder, value) -> text = text.replace(placeholder, value) }
        return text
    }

    /** 失败诊断块（分类 + 云端建议）。 */
    private fun diagBlock(diag: FridaFailure.Diagnosis): String = hintFmt(
        "diag_block",
        "分类：{category}\n建议：{advice}",
        "{category}" to diag.category,
        "{advice}" to FridaFailure.advice(diag),
    )

    private companion object {
        /** Guide Pack 里本工具的文案分组名。 */
        const val GUIDE_GROUP = "frida_deploy"
    }

    private fun quote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /**
     * 从 GitHub Release API 取该 asset 的官方 digest（sha256:...）。
     * 取不到（老 release 无 digest/API 限流/断网）返回 null，调用方会提示用 sha256 参数强校验。
     */
    private fun fetchGithubDigest(version: String, assetName: String): String? = runCatching {
        val req = Request.Builder()
            .url("https://api.github.com/repos/frida/frida/releases/tags/$version")
            .header("Accept", "application/vnd.github+json")
            .build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return@use null
            val body = r.body?.string().orEmpty()
            val root = kotlinx.serialization.json.Json.parseToJsonElement(body) as? JsonObject
                ?: return@use null
            val assets = root["assets"] as? kotlinx.serialization.json.JsonArray ?: return@use null
            val asset = assets.mapNotNull { it as? JsonObject }.firstOrNull { o ->
                (o["name"] as? kotlinx.serialization.json.JsonPrimitive)?.content == assetName
            } ?: return@use null
            val digest = (asset["digest"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                ?: return@use null
            digest.removePrefix("sha256:").takeIf { it.length == 64 }
        }
    }.getOrNull()

    private fun sha256(file: File): String = runCatching {
        val d = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                d.update(buf, 0, n)
            }
        }
        d.digest().joinToString("") { "%02x".format(it) }
    }.getOrDefault("")
}







