package com.mobileagent.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 昂贵动作识别（纯逻辑，可单测）。
 *
 * 路线闸门用：安装软件包、下载较大文件、改系统/刷机这类动作一旦开始，代价高且可能不可逆，
 * 必须先让用户确认方案。识别只做保守判断——宁可漏拦，不误伤普通读写命令。
 *
 * **PRoot 沙箱例外（2026-10 复审 P0-4①）**：`run_shell` 带 `env=linux` 时，
 * apt/pip/npm 安装、`git clone`、`curl -o` 下载都发生在内置 Ubuntu 的 rootfs 里
 * （App 私有目录、删掉 rootfs 即可完全回退，不触碰系统分区），不属于"昂贵/不可逆"，
 * 不应触发路线闸门（真机曾因此 8 次拦住 `apt-get install`，用户看到任务被阻塞）。
 * `pm install/uninstall`（宿主真实变更）与挂载操作不在豁免范围内。
 */
object HeavyActionDetector {

    private val json = Json { ignoreUnknownKeys = true }

    private val INSTALL = Regex(
        """\b(apt|apt-get|dpkg|pip3?|pipx|npm|pnpm|yarn|pkg|gem|go|cargo|composer)\b[^|;&\n]*\b(install|add|update|upgrade)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val GIT_CLONE = Regex("""\bgit\s+clone\b""", RegexOption.IGNORE_CASE)
    private val PM_CHANGE = Regex("""\bpm\s+(install|uninstall)\b""", RegexOption.IGNORE_CASE)
    private val DOWNLOAD = Regex("""\b(curl|wget)\b[^|;&\n]*?\s(-o|--output)\s*([^\s|;&]+)""", RegexOption.IGNORE_CASE)
    // 2026-10-19 审计：旧规则 \bmount\b 把只读命令里的 "mount" 字样也当成挂载，
    // 真机误拦过一次 read_file/ndk-build 排查（命令里只是提到 mount）。改成只认真正的
    // mount/umount 调用：命令开头或 ; & | su -c / sh -c 之后，且后面跟 -/--/路径/remount。
    private val MOUNT = Regex(
        """(?im)(?:^|[;&|]|\bsu\s+-c\s*['"]?|\bsh\s+-c\s*['"]?)\s*['"]?\s*(?:/\S+/)?(?:mount|umount)\b(?=\s+(?:-|--|/|remount))""",
    )

    /**
     * 这条 `run_shell` 是否跑在内置 Linux（PRoot）沙箱里。
     * 只读参数里的 `env`；其它写法（"LINUX"、两侧空白）也容忍。
     */
    fun isLinuxGuest(argsJson: String): Boolean = runCatching {
        val args = json.parseToJsonElement(argsJson) as? JsonObject
        (args?.get("env") as? JsonPrimitive)?.content?.trim()?.equals("linux", ignoreCase = true) == true
    }.getOrDefault(false)

    /** @return 人类可读的动作描述；不是昂贵动作返回 null。 */
    fun label(toolName: String, argsJson: String): String? {
        if (toolName == "download_file") return "下载文件"
        if (toolName != "run_shell") return null
        val command = runCatching {
            (json.parseToJsonElement(argsJson) as? JsonObject)
                ?.get("command")?.let { (it as? JsonPrimitive)?.content }
        }.getOrNull()?.trim().orEmpty()
        if (command.isEmpty()) return null

        // PRoot 沙箱内的依赖安装/克隆/下载 = 可完全回退（删 files/linux/rootfs 即还原），不拦。
        // 注意：`pm install/uninstall` 是宿主侧真实变更（且 guest 里没有 pm），始终保留判定。
        val linuxGuest = isLinuxGuest(argsJson)
        if (!linuxGuest) {
            INSTALL.find(command)?.let { return "安装/更新软件包：" + snippet(command) }
            GIT_CLONE.find(command)?.let { return "克隆代码仓库：" + snippet(command) }
            DOWNLOAD.find(command)?.let { m ->
                val target = m.groupValues.getOrNull(3).orEmpty()
                // 下载到 /dev/null 只是测连通性，不算昂贵动作
                if (target.isNotBlank() && target != "/dev/null") return "下载文件：" + snippet(command)
            }
        }
        PM_CHANGE.find(command)?.let { return "安装/卸载应用：" + snippet(command) }
        MOUNT.find(command)?.let { return "挂载文件系统：" + snippet(command) }
        return null
    }

    private fun snippet(command: String): String =
        command.replace("\n", " ").trim().take(80)
}
