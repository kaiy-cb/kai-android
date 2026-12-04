package com.mobileagent.toolchain

import android.content.Context
import com.mobileagent.data.repo.CloudPackStore
import com.mobileagent.execution.LinuxEnv
import com.mobileagent.execution.ShellExecutor
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.JsonObject

/** 云端领域正文（工具链探测/用法）：断网/未登录时用极短中性兜底。 */
private fun probeText(key: String, fallback: String): String =
    CloudPackStore.text(key) ?: fallback

/**
 * 手机上的"电脑工具链"：在内置 Ubuntu（PRoot）里装 x86 时代常用的开源工具。
 *
 * 为什么：jadx/apktool（JVM）、frida-tools（pip）、radare2/rizin、node/npm、
 * 构建工具链都是"电脑工具"，但它们多数有 Linux/ARM 版本 —— 手机内置 Linux 就能跑，
 * 不需要一台真电脑。真正 x86-only 的重工具（IDA/Ghidra 大项目）再走远程服务器方案。
 */
data class ToolchainProfile(
    val id: String,
    val title: String,
    val aptPackages: List<String>,
    val pipPackages: List<String> = emptyList(),
)

object ToolchainProfiles {

    val base = ToolchainProfile(
        id = "base",
        title = "基础（Java/Python/curl/git）",
        aptPackages = listOf("openjdk-17-jre-headless", "python3", "python3-pip", "curl", "wget", "unzip", "git"),
    )

    val reverse = ToolchainProfile(
        id = "reverse",
        title = "逆向全家桶（apktool/radare2/frida）",
        // 真机取证 2026-11-16：Ubuntu 24.04 源里没有 jadx 包（apt 直接 Unable to locate），
        // 写进来永远装不上、还会拖累同批安装（dpkg 报错连累 radare2）；jadx 走云端 apk_analysis
        // 或让模型用 run_shell 从 GitHub release 下载解压。frida-tools/frida-dexdump 走 pip。
        aptPackages = base.aptPackages + listOf("apktool", "radare2"),
        pipPackages = listOf("frida-tools", "frida-dexdump"),
    )

    val web = ToolchainProfile(
        id = "web",
        title = "前端/网站（node/npm）",
        aptPackages = listOf("nodejs", "npm", "git", "curl"),
    )

    val dev = ToolchainProfile(
        id = "dev",
        title = "开发编译（build-essential/python/git）",
        aptPackages = listOf("build-essential", "git", "python3", "python3-pip", "cmake", "pkg-config"),
    )

    val all: List<ToolchainProfile> = listOf(base, reverse, web, dev)

    fun byId(id: String): ToolchainProfile? = all.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) }

    /**
     * 安装命令（纯逻辑，可单测）：apt 更新一次 → 安装包 → pip 包。
     * pip 必须带 --break-system-packages：rootfs 是 Ubuntu 24.04（PEP 668），不带会直接拒装
     * ——真机取证 2026-11-16：reverse profile 装完后 frida-tools 一直缺失就是这个原因。
     */
    fun installCommands(profile: ToolchainProfile): List<String> = buildList {
        add("export DEBIAN_FRONTEND=noninteractive")
        add("apt-get update -qq")
        if (profile.aptPackages.isNotEmpty()) {
            add("apt-get install -y --no-install-recommends " + profile.aptPackages.joinToString(" "))
        }
        if (profile.pipPackages.isNotEmpty()) {
            add("pip3 install --no-cache-dir -q --break-system-packages " + profile.pipPackages.joinToString(" "))
        }
    }

    /** 检查命令（纯逻辑）：只读，逐项报告版本/缺失。 */
    fun checkCommand(): String = listOf(
        "echo -n 'arch: '; uname -m",
        "echo -n 'java: '; java -version 2>&1 | head -1 || echo MISSING",
        "echo -n 'python3: '; python3 --version 2>&1 || echo MISSING",
        "echo -n 'pip3: '; pip3 --version 2>&1 | head -1 || echo MISSING",
        "echo -n 'git: '; git --version 2>&1 || echo MISSING",
        "echo -n 'node: '; node --version 2>&1 || echo MISSING",
        "echo -n 'jadx: '; jadx --version 2>&1 | head -1 || echo MISSING",
        "echo -n 'apktool: '; apktool --version 2>&1 | head -1 || echo MISSING",
        "echo -n 'frida: '; frida --version 2>&1 | head -1 || echo MISSING",
        "echo -n 'rizin: '; rizin -v 2>&1 | head -1 || echo MISSING",
        "echo -n 'r2: '; r2 -v 2>&1 | head -1 || echo MISSING",
    ).joinToString("; ")
}

/**
 * 工具链工具：一个入口完成「检查手机里有哪些电脑工具」和「一键安装」。
 *
 * 安装全部在内置 Linux（PRoot Ubuntu）里进行，不影响 Android 系统本身；
 * 需要先在「设置 → Linux 终端环境」下载安装（只装一次，之后离线可用）。
 */
@Singleton
class ToolchainTools @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shell: ShellExecutor,
) {

    fun all(): List<AgentTool> = listOf(LinuxToolchainTool(context, shell))
}

private class LinuxToolchainTool(
    private val context: Context,
    private val shell: ShellExecutor,
) : AgentTool {

    override val name = "linux_toolchain"
    override val description = "内置 Linux 里检查/安装电脑工具链（jadx/frida 等）。"
    override val parameters = schemaObject(
        properties = mapOf(
            "mode" to prop("string", "", listOf("check", "install")),
            "profile" to prop("string", "", ToolchainProfiles.all.map { it.id }),
        ),
        required = listOf("mode"),
    )

    override val risk = ToolRisk.MEDIUM

    override suspend fun execute(args: JsonObject): ToolResult {
        val mode = args.str("mode")?.trim()?.lowercase() ?: "check"
        if (!LinuxEnv.isReady(context)) {
            return ToolResult.error(
                "内置 Linux 环境还没装：请到「设置 → Linux 终端环境」下载安装（一次即可，之后离线可用）。" +
                    "装好后重试 linux_toolchain。",
            )
        }
        val profileId = args.str("profile")?.trim()?.takeIf { it.isNotBlank() } ?: "base"
        if (mode == "check") {
            val r = shell.execLinux(ToolchainProfiles.checkCommand(), timeoutMs = 60_000)
            val body = (r.stdout + "\n" + r.stderr).trim()
            val missing = body.lineSequence().filter { it.contains("MISSING") }.map { it.substringBefore(":").trim() }.toList()
            return ToolResult.ok(
                "内置 Linux 工具链检查（exit=${r.exitCode}）：\n$body\n\n" +
                    if (missing.isEmpty()) {
                        probeText("toolchain.probe.all_present", "常用工具已齐，缺的就用 install 补齐。")
                    } else {
                        "缺少：${missing.joinToString("、")}\n" +
                            probeText("toolchain.probe.missing", "可用 linux_toolchain mode=install 补齐。")
                    },
            )
        }
        if (mode != "install") return ToolResult.error("mode 只能是 check / install")
        val profile = ToolchainProfiles.byId(profileId)
            ?: return ToolResult.error("没有这个 profile：$profileId；可用：${ToolchainProfiles.all.joinToString(", ") { it.id }}")
        // 审计 P1：execLinux 每条都是新 bash，`export DEBIAN_FRONTEND` 单独执行会失效 → 整段一次跑
        val script = ToolchainProfiles.installCommands(profile).joinToString("\n")
        val install = shell.execLinux(script, timeoutMs = 900_000)
        val log = StringBuilder().apply {
            appendLine("\$ <install script>")
            appendLine(script.take(2_000))
            appendLine("--- output ---")
            appendLine((install.stdout + "\n" + install.stderr).trim().takeLast(3_000))
        }
        val failed = if (install.ok) null else "安装脚本 exit=${install.exitCode}"
        val check = shell.execLinux(ToolchainProfiles.checkCommand(), timeoutMs = 60_000)
        val tail = (check.stdout + "\n" + check.stderr).trim()
        return if (failed != null) {
            ToolResult.error("安装中断在：$failed\n\n$log\n\n当前状态：\n$tail")
        } else {
            ToolResult.ok(
                "已安装 profile=${profile.id}（${profile.title}）。\n\n$log\n当前状态：\n$tail\n\n" +
                    probeText("toolchain.probe.usage", "用法：所有命令用 run_shell env=\"linux\" 执行。"),
            )
        }
    }
}
