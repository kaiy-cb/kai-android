package com.mobileagent.tools.apk

import android.content.Context
import com.mobileagent.cases.CaseEvidence
import com.mobileagent.cases.CaseStore
import com.mobileagent.data.repo.CloudPackStore
import com.mobileagent.execution.LinuxEnv
import com.mobileagent.execution.ShellExecutor
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.bool
import com.mobileagent.tools.str
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonObject

/** 复审 P1-1：宿主路径 → 内置 Linux guest 可见路径（映射不了返回 null，调用方必须报错）。 */
private fun guestForExec(host: String): String? =
    com.mobileagent.tools.shell.ShellTools.guestPathForExec(host)

/** 云端报告正文（脱壳/重打包排错建议）：断网/未登录时用极短中性兜底。 */
private fun repackText(key: String, fallback: String): String =
    CloudPackStore.text(key) ?: fallback

/** 重打包/脱壳命令构造（纯逻辑，可单测；顺序错了会白跑十分钟）。 */
object RepackLab {

    fun quote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /** no-op 基线：解包 → 回编 → 自签名 → 验签。不改任何逻辑，先证明"能装能冷启"。 */
    fun baselineCommands(workdir: String, apk: String): List<String> = listOf(
        "cd ${quote(workdir)}",
        "command -v apktool >/dev/null || { echo NO_APKTOOL; exit 11; }",
        "command -v apksigner >/dev/null || { echo NO_APKSIGNER; exit 12; }",
        "apktool d -f -o out ${quote(apk)}",
        "apktool b out -o base_noop.apk",
        "test -f kai.keystore || keytool -genkeypair -keystore kai.keystore -alias kai -keyalg RSA -keysize 2048 -validity 3650 -storepass kai123456 -keypass kai123456 -dname CN=KAI",
        "apksigner sign --ks kai.keystore --ks-pass pass:kai123456 --key-pass pass:kai123456 --out signed_noop.apk base_noop.apk",
        "apksigner verify --print-certs signed_noop.apk",
        "ls -l signed_noop.apk",
    )

    /** 动态脱壳：frida-dexdump 通过本机 frida 服务端拉取运行时 dex。 */
    fun unpackCommands(workdir: String, packageName: String, port: Int = 27042): List<String> = listOf(
        "cd ${quote(workdir)}",
        "command -v frida-dexdump >/dev/null || pip3 install -q --break-system-packages frida-dexdump",
        "mkdir -p dex",
        "frida-dexdump -H 127.0.0.1:$port -f ${quote(packageName)} -o dex",
        "ls -l dex | head -20",
    )

    /** sed 替换串里的特殊字符转义（分隔符用 |，所以 | & \ 都要转义）。 */
    fun sedEscape(s: String): String =
        s.replace("\\", "\\\\").replace("|", "\\|").replace("&", "\\&")

    /** 一条补丁：smali 文件 glob | 原文 | 替换。 */
    data class Edit(val glob: String, val from: String, val to: String)

    /** 解析多行补丁（空行与 # 注释忽略）；格式不对返回 null 由调用方报错。 */
    fun parseEdits(raw: String): List<Edit>? {
        val edits = raw.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { line ->
                val parts = line.split("|", limit = 3)
                if (parts.size != 3 || parts[0].isBlank() || parts[1].isEmpty()) return null
                Edit(parts[0].trim(), parts[1], parts[2])
            }
        return edits.ifEmpty { null }
    }

    /** 改包补丁流水线（P0④）：解包 → 逐条 smali 文本替换 → 回编 → 自签 → 验签。 */
    fun patchCommands(workdir: String, apk: String, edits: List<Edit>): List<String> {
        val cmds = mutableListOf(
            "cd ${quote(workdir)}",
            "command -v apktool >/dev/null || { echo NO_APKTOOL; exit 11; }",
            "command -v apksigner >/dev/null || { echo NO_APKSIGNER; exit 12; }",
            "rm -rf out patched.apk signed_patched.apk",
            "apktool d -f -o out ${quote(apk)}",
        )
        edits.forEach { e ->
            val expr = "s|" + sedEscape(e.from) + "|" + sedEscape(e.to) + "|g"
            cmds += "find out -type f -name ${quote(e.glob)} -exec sed -i ${quote(expr)} {} +"
        }
        cmds += listOf(
            "apktool b out -o patched.apk",
            "test -f kai.keystore || keytool -genkeypair -keystore kai.keystore -alias kai -keysize 2048 -validity 3650 -storepass kai123456 -keypass kai123456 -dname CN=KAI",
            "apksigner sign --ks kai.keystore --ks-pass pass:kai123456 --key-pass pass:kai123456 --out signed_patched.apk patched.apk",
            "apksigner verify --print-certs signed_patched.apk",
            "ls -l signed_patched.apk",
        )
        return cmds
    }

    /** 一条 so 补丁：lib 文件名（在 APK 的 lib/<abi>/ 下按名找）| 文件内偏移 | 替换字节（十六进制串）。 */
    data class SoEdit(val lib: String, val offset: String, val hex: String)

    /** 解析 so 补丁多行输入；偏移须是 0x…/十进制、hex 须为偶数位十六进制，否则返回 null 由调用方报错。 */
    fun parseSoEdits(raw: String): List<SoEdit>? {
        val edits = raw.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { line ->
                val parts = line.split("|", limit = 3)
                if (parts.size != 3 || parts[0].isBlank()) return null
                val lib = parts[0].trim()
                val offset = parts[1].trim()
                val hex = parts[2].trim().replace(" ", "")
                if (lib.contains("/") || lib.contains("..")) return null
                val offDigits = offset.removePrefix("0x").removePrefix("0X")
                if (offDigits.isEmpty() || offDigits.toLongOrNull(16) == null) return null
                if (hex.isEmpty() || hex.length % 2 != 0 || !hex.matches(Regex("^[0-9a-fA-F]+$"))) return null
                SoEdit(lib, offDigits, hex.lowercase())
            }
        return edits.ifEmpty { null }
    }

    /**
     * so 二进制补丁流水线（2026-11-16 逆向 P0④ v2）：unzip 解包 → r2 按**文件偏移**写十六进制
     * → zip 回编（resources.arsc 免压缩：targetSdk 30+ 要求它 uncompressed+aligned，压了装不上）
     * → zipalign → 自签 → 验签。
     *
     * r2 用 `e io.va=false` 强制文件偏移寻址：不做 ELF 段地址换算，模型从 xxd/r2 看到的
     * 偏移直接可用，行为确定。常用 NOP 字节：arm64=1f2003d5、arm(ARM)=00f020e3、
     * thumb=00bf、x86_64=90（写在描述里，模型自己展开，工具保持"笨而可靠"）。
     */
    fun soPatchCommands(workdir: String, apk: String, edits: List<SoEdit>): List<String> {
        val cmds = mutableListOf(
            "cd ${quote(workdir)}",
            "command -v unzip >/dev/null || { echo NO_UNZIP; exit 13; }",
            "command -v zip >/dev/null || { echo NO_ZIP; exit 15; }",
            "command -v zipalign >/dev/null || { echo NO_ZIPALIGN; exit 16; }",
            "command -v r2 >/dev/null && command -v radare2 >/dev/null 2>&1 || { echo NO_R2_CHECK; } ; command -v r2 >/dev/null || command -v radare2 >/dev/null || { echo NO_R2; exit 14; }",
            "command -v apksigner >/dev/null || { echo NO_APKSIGNER; exit 12; }",
            "rm -rf sp_out unsigned_so.apk aligned_so.apk signed_so_patched.apk",
            "unzip -q -o ${quote(apk)} -d sp_out",
        )
        edits.forEach { e ->
            val len = e.hex.length / 2
            // 找目标 so：lib 名可能出现在 lib/arm64-v8a/ 等多个 abi 目录，取第一个
            cmds += "SO=$(find sp_out/lib* -type f -name ${quote(e.lib)} 2>/dev/null | head -1); test -n \"\$SO\" || { echo SO_NOT_FOUND:${e.lib}; exit 20; }"
            cmds += "echo \"[so-patch] \$SO @ 0x${e.offset} (${len} bytes)\"; echo -n '  before: '; xxd -s 0x${e.offset} -l $len \"\$SO\" | head -2"
            // r2 可执行名兜底：Ubuntu 包同时提供 r2/radare2，个别精简环境只有其一
            cmds += "R2BIN=$(command -v r2 || command -v radare2); \"\$R2BIN\" -w -q -c 'e io.va=false; s 0x${e.offset}; wx ${e.hex}' \"\$SO\""
            cmds += "echo -n '  after:  '; xxd -s 0x${e.offset} -l $len \"\$SO\" | head -2"
        }
        cmds += listOf(
            "(cd sp_out && zip -q -r -X ../unsigned_so.apk . -x resources.arsc)",
            "test -f sp_out/resources.arsc && (cd sp_out && zip -q -X -0 ../unsigned_so.apk resources.arsc) || echo \"(no resources.arsc，跳过免压缩)\"",
            "zipalign -f 4 unsigned_so.apk aligned_so.apk",
            "test -f kai.keystore || keytool -genkeypair -keystore kai.keystore -alias kai -keyalg RSA -keysize 2048 -validity 3650 -storepass kai123456 -keypass kai123456 -dname CN=KAI",
            "apksigner sign --ks kai.keystore --ks-pass pass:kai123456 --key-pass pass:kai123456 --out signed_so_patched.apk aligned_so.apk",
            "apksigner verify --print-certs signed_so_patched.apk",
            "ls -l signed_so_patched.apk",
        )
        return cmds
    }
}

/**
 * 脱壳 + 重打包工作台（用户点名项）：不再只给"计划"，直接执行。
 *
 * - baseline：apktool 解包/回编 + keytool 自签 + apksigner 签名/验签（no-op 基线，先证明可安装）；
 * - unpack：frida-dexdump 连本机 Frida 服务端拉运行时 dex（先 frida_deploy）。
 */
@Singleton
class RepackLabTool @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shell: ShellExecutor,
    private val cases: CaseStore,
) : AgentTool {

    override val name = "apk_repack_lab"
    override val description = "手机内置 Linux 里执行重打包/脱壳。"
    override val parameters = schemaObject(
        properties = mapOf(
            "mode" to prop("string", "", listOf("baseline", "unpack", "patch", "so_patch")),
            "edits" to prop(
                "string",
                "补丁，每行三段用|分隔。patch 模式：smali文件glob|原文|替换。" +
                    "so_patch 模式：lib名.so|文件内偏移|十六进制字节（如 libgame.so|0x1234|1f2003d5；NOP：arm64=1f2003d5，arm=00f020e3，thumb=00bf，x86_64=90）",
            ),
            "target" to prop("string", ""),
            "package" to prop("string", ""),
            "timeout_ms" to prop("integer", "超时毫秒（默认 300000，上限 1800000）"),
            "verify" to prop("boolean", ""),
        ),
        required = listOf("mode"),
    )

    override val risk = ToolRisk.HIGH

    override suspend fun execute(args: JsonObject): ToolResult {
        val mode = args.str("mode")?.trim()?.lowercase() ?: return ToolResult.error("缺少 mode")
        if (!LinuxEnv.isReady(context)) {
            return ToolResult.error("内置 Linux 未安装：设置 → Linux 终端环境下载一次（apktool/apksigner 在里面跑）。")
        }
        val target = args.str("target")?.trim()
        val pkg = args.str("package")?.trim()
        val baseName = when (mode) {
            "baseline" -> {
                if (target == null) return ToolResult.error("baseline 需要 target（APK 路径）")
                File(target).nameWithoutExtension.ifBlank { "sample" }
            }
            "unpack" -> pkg ?: return ToolResult.error("unpack 需要 package")
            "patch" -> {
                if (target == null) return ToolResult.error("patch 需要 target（APK 路径）")
                File(target).nameWithoutExtension.ifBlank { "sample" }
            }
            "so_patch" -> {
                if (target == null) return ToolResult.error("so_patch 需要 target（APK 路径）")
                File(target).nameWithoutExtension.ifBlank { "sample" }
            }
            else -> return ToolResult.error("mode 只能是 baseline / unpack / patch / so_patch")
        }
        if (cases.current() == null) cases.start("重打包/脱壳 · $baseName", "reverse", target ?: pkg)
        val workdir = File(cases.root(), cases.current()!!.id + "/lab").apply { mkdirs() }
        // 复审 P1-1：案件目录/APK 都是宿主 `/storage/emulated/0/...`，guest 里不存在。
        // 必须翻译成 /sdcard/... 再进脚本，否则 apktool 第一步就写不进产物。
        val workdirGuest = guestForExec(workdir.absolutePath)
            ?: return ToolResult.error(
                "案件工作目录无法映射进内置 Linux：${workdir.absolutePath}\n" +
                    "请确认「所有文件访问」权限已授予（案件目录在 /sdcard/KAI/cases 下）。",
            )
        val timeout = (args["timeout_ms"]?.toString()?.toIntOrNull() ?: 300_000).coerceIn(30_000, 1_800_000)
        val commands = when (mode) {
            "baseline" -> {
                val targetHost = File(target!!).absolutePath
                if (!File(targetHost).isFile) return ToolResult.error("target APK 不存在：$targetHost")
                val targetGuest = guestForExec(targetHost)
                    ?: return ToolResult.error(
                        "target APK 无法映射进内置 Linux：$targetHost（请放到 /sdcard 或 /data/local/tmp 下再试）",
                    )
                RepackLab.baselineCommands(workdirGuest, targetGuest)
            }
            "patch" -> {
                val edits = RepackLab.parseEdits(args.str("edits").orEmpty())
                    ?: return ToolResult.error("edits 为空或格式不对：每行 smali glob|原文|替换")
                val targetGuest = guestForExec(File(target!!).absolutePath)
                    ?: return ToolResult.error("target APK 无法映射进内置 Linux：${File(target).absolutePath}")
                RepackLab.patchCommands(workdirGuest, targetGuest, edits)
            }
            "so_patch" -> {
                val edits = RepackLab.parseSoEdits(args.str("edits").orEmpty())
                    ?: return ToolResult.error("edits 为空或格式不对：每行 lib名.so|偏移|十六进制字节（如 libgame.so|0x1234|1f2003d5）")
                val targetGuest = guestForExec(File(target!!).absolutePath)
                    ?: return ToolResult.error("target APK 无法映射进内置 Linux：${File(target).absolutePath}")
                RepackLab.soPatchCommands(workdirGuest, targetGuest, edits)
            }
            else -> RepackLab.unpackCommands(workdirGuest, pkg!!)
        }
        // 审计 P0：execLinux 每次都是新 bash，逐条执行会丢掉 cd/变量，产物根本不在案件目录。
        // 整段脚本必须一次执行（脚本内部用 && / set -e 控制失败中断）。
        val script = "set -e\n" + commands.joinToString("\n")
        val r = shell.execLinux(script, timeoutMs = timeout.toLong())
        val output = (r.stdout + "\n" + r.stderr).trim()
        val log = StringBuilder().apply {
            appendLine("$ <script>")
            appendLine(script)
            appendLine("--- output ---")
            appendLine(output.takeLast(4_000))
        }
        val failed: String? = if (!r.ok) {
            when {
                output.contains("NO_APKTOOL") ->
                    repackText("apk.report.repack_no_apktool", "缺少 apktool：先装 linux_toolchain reverse。")
                output.contains("NO_APKSIGNER") ->
                    repackText("apk.report.repack_no_apksigner", "缺少 apksigner：在内置 Linux 里安装。")
                else -> "脚本退出码=${r.exitCode}（看下面日志定位哪一步失败）"
            }
        } else {
            null
        }
        val outDir = when (mode) {
            "baseline" -> File(workdir, "signed_noop.apk")
            "patch" -> File(workdir, "signed_patched.apk")
            "so_patch" -> File(workdir, "signed_so_patched.apk")
            else -> File(workdir, "dex")
        }
        val exists = when (mode) {
            "baseline", "patch", "so_patch" -> outDir.isFile
            else -> outDir.isDirectory && (outDir.listFiles()?.any { it.name.endsWith(".dex") } == true)
        }
        val logFile = File(workdir, "lab-${mode}-log.txt").apply { writeText(log.toString()) }
        cases.append(CaseEvidence(System.currentTimeMillis(), "tool", "apk_repack_lab: $mode ${if (exists) "成功" else "失败"}", log.toString().take(600), logFile.absolutePath))
        if (!exists) {
            return ToolResult.error(
                "执行未完成：${failed}\n\n${log}\n\n" +
                    repackText("apk.report.repack_fail_hint", "先装 apktool/apksigner；unpack 需 frida 服务端。"),
            )
        }
        val detail = when (mode) {
            "baseline" -> "签名 APK：${outDir.absolutePath}\n" +
                repackText("apk.report.baseline_note", "no-op 基线：先验证能装能冷启，再 patch。")
            "patch" -> "签名 APK：${outDir.absolutePath}\n" + repackText("apk.report.patch_note", "补丁已回编并重新签名；替换条数与命中文件见日志。")
            "so_patch" -> "签名 APK：${outDir.absolutePath}\n" +
                repackText("apk.report.so_patch_note", "so 补丁已写入并重新签名（r2 按文件偏移写十六进制；before/after 对比见日志）。注意：签名变了，带签名校验的目标 App 还需配合去校验补丁。")
            else -> "DEX 输出：${outDir.absolutePath}（" + (outDir.listFiles()?.size ?: 0) + " 个文件）"
        }
        // no-op 基线闭环：可选安装 + 冷启动 + 崩溃检查（用户要求"能装能冷启"才算过）
        var verifyText = ""
        if (mode == "baseline" && args.bool("verify") == true) {
            val pkg = runCatching {
                context.packageManager.getPackageArchiveInfo(outDir.absolutePath, 0)?.packageName
            }.getOrNull()
            if (pkg.isNullOrBlank()) {
                verifyText = "\n安装验证：无法从 APK 解析包名，已跳过（可手动 pm install 验证）"
            } else {
                val install = shell.exec(
                    "cp ${RepackLab.quote(outDir.absolutePath)} /data/local/tmp/kai_noop.apk && " +
                        "pm install -r -d /data/local/tmp/kai_noop.apk 2>&1",
                    asRoot = true, timeoutMs = 120_000,
                )
                val installed = install.stdout.contains("Success") || install.stdout.contains("success")
                val launched = if (installed) shell.exec(
                    "monkey -p $pkg -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; sleep 4; " +
                        "echo PID=$(pidof $pkg); " +
                        "logcat -d -t 300 2>/dev/null | grep -E 'FATAL EXCEPTION|AndroidRuntime' | grep -i '$pkg' | tail -3",
                    asRoot = true, timeoutMs = 60_000,
                ) else null
                val pid = launched?.stdout?.lineSequence()?.firstOrNull { it.startsWith("PID=") }?.removePrefix("PID=")?.trim().orEmpty()
                val crash = launched?.stdout?.lines()?.filter { it.contains("FATAL") || it.contains("AndroidRuntime") }.orEmpty()
                verifyText = buildString {
                    appendLine()
                    appendLine("== no-op 基线验证 ==")
                    appendLine("包名：$pkg")
                    appendLine("安装：${if (installed) "成功" else "失败（" + (install.stdout + install.stderr).take(300) + "）"}")
                    if (installed) {
                        appendLine("冷启动：${if (pid.isNotBlank()) "进程存活 pid=$pid ✅" else "没看到进程（可能启动页后退出/被拦截）"}")
                        appendLine("崩溃日志：${if (crash.isEmpty()) "无 FATAL ✅" else crash.joinToString("\n")}")
                    }
                }
                cases.append(CaseEvidence(System.currentTimeMillis(), "tool", "no-op 基线验证", verifyText.take(600)))
            }
        }
        return ToolResult.ok("$detail$verifyText\n\n日志：${logFile.absolutePath}\n\n${log.toString().takeLast(1_000)}")
    }
}



