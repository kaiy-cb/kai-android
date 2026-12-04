package com.mobileagent.tools.shell

import com.mobileagent.frida.FridaCommands

import android.content.Context
import com.mobileagent.data.repo.KaiHome
import com.mobileagent.execution.ShellExecutor
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ApprovalGate
import com.mobileagent.tools.RunContextHolder
import com.mobileagent.service.PermissionKind
import com.mobileagent.service.PermissionRequestNotice
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.WorkspaceHolder
import com.mobileagent.tools.bool
import com.mobileagent.tools.int
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import com.mobileagent.util.headTailClip
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * 终端与文件工具集 —— Agent 的"手和脚"。
 *
 * 这是文件/系统类任务的默认手段：看目录、读文件、下载、查进程等都应该走这里，
 * 而不是启动文件管理器 App 去点按（UI 自动化只用于操作 App 界面本身）。
 */
@Singleton
class ShellTools @Inject constructor(
    private val shell: ShellExecutor,
    private val approval: ApprovalGate,
    private val settings: com.mobileagent.data.settings.SettingsRepository,
    @ApplicationContext private val context: Context,
) {

    companion object {
        /**
         * run_shell 一次结果的字符上限（首 2/3 + 尾 1/3，见 [capShellOutput]）。
         *
         * 2026-11-08 成本复盘（真机 0.1.150）：文件分析任务 165.3s / 输入 81.2k，大命令输出
         * 每个约 20k 字符（≈5k tokens），而工具结果会进历史、**之后每一步都重发**。
         * 工具层先收到 8k（≈2k tokens），配合 AgentLoop 的按类型 6k 上限 + 全文落盘兜底：
         * 模型仍能先用 head/tail/grep 缩小范围或 read_file 读全文，不牺牲正确性。
         */
        internal const val MAX_OUTPUT_CHARS = 8_000

        /**
         * 目录全量扫描（du/find 扫共享存储）的超时上限。
         *
         * 真机证据（2026-11-08）：Linux PRoot 里一次 `du` 全量扫 /sdcard 吃满 120s 被 kill，
         * 这一轮纯浪费（模型随后还得换写法重试）。这类命令的正确做法是 list_dir /
         * `-maxdepth 1` / 指定子目录，不值得等 2 分钟拿一个用户看不到全部结果的扫描。
         */
        internal const val SCAN_GUARD_TIMEOUT_MS = 20_000L

        /** 命中扫描守卫且超时时必须给模型的改法（别让它原路重试）。 */
        internal const val SCAN_TIMEOUT_HINT =
            "目录扫描超时：请改用 list_dir，或加 -maxdepth 1 / 指定具体子目录，不要扫描整个共享存储" +
                "（/sdcard、/storage/emulated）；只需大小时用 `du -sh <子目录>`。"

        /**
         * 「工具探测惯性」指路表（2026-11-18 深度体验实测：AI 在 Android shell 里
         * command -v frida / 全盘 find frida 翻了 9 步也不想起 frida_deploy / env=linux；
         * 同类惯性还出现在抓包/jadx/Ghidra/python/编译器/node 上——提示词提醒过但模型不看）。
         * 命中即在本条命令的结果尾部追加指路提示——在错误发生的当场纠正，不靠模型记提示词。
         * 每条 pattern 只匹配「探测形态」（command -v / which / --version / find 翻文件），
         * 不按裸工具名一刀切，避免把 env=linux 里的正常使用误伤。
         */
        internal data class ProbeHint(val pattern: Regex, val hint: String)

        internal val PROBE_HINTS: List<ProbeHint> = listOf(
            ProbeHint(
                Regex("""(?i)(command\s+-v\s+frida|which\s+frida|type\s+frida|${Regex.escape(FridaCommands.serverBase())}\s+--?version|\bfind\b[^;&|]{0,80}frida|\bls\b[^;&|]{0,60}frida)"""),
                "[KAI·指路] Frida 不在 Android shell 里，别再翻 /data /system：" +
                    "① 直接调 frida_deploy 工具部署并启动 ${FridaCommands.serverBase()}（一步到位）；" +
                    "② 或 run_shell 带 env=linux 用内置 Ubuntu（已装 frida/frida-ps CLI）。",
            ),
            ProbeHint(
                Regex("""(?i)((command\s+-v|which|type)\s+(tcpdump|mitmproxy|mitmdump|tshark|wireshark|charles)\b|(tcpdump|mitmproxy|mitmdump|tshark)\s+--?version|\bfind\b[^;&|]{0,80}(tcpdump|mitmproxy))"""),
                "[KAI·指路] 抓包别在 Android shell 里翻工具：" +
                    "① capture_workbench 工具是 mitmproxy 抓包工作台（start/stop/export HAR，需内置 Linux）；" +
                    "② tcpdump 抓包/离线分析用 run_shell env=linux（内置 Ubuntu 已装好）。",
            ),
            ProbeHint(
                Regex("""(?i)((command\s+-v|which|type)\s+(jadx|apktool)\b|(jadx|apktool)\s+--?version|\bfind\b[^;&|]{0,80}(jadx|apktool))"""),
                "[KAI·指路] 反编译别在 Android shell 里找 jadx/apktool：" +
                    "① 云端 cloud_run 能力 apk_analysis（jadx/apktool 已装好，上传 APK 即出源码+资源）；" +
                    "② 或 run_shell env=linux（内置 Ubuntu）里安装使用。",
            ),
            ProbeHint(
                Regex("""(?i)((command\s+-v|which|type)\s+(ghidra|analyzeHeadless|ida64|ida32|idaq)\b|\bfind\b[^;&|]{0,80}ghidra|(ghidra|ida64)\s+--?version)"""),
                "[KAI·指路] Ghidra/IDA 不用装本机：云端 cloud_run 能力 binary_analysis" +
                    "（Ghidra 12.2 + rizin/binwalk/yara/dex2jar 全套，上传即分析；IDA 是商业软件不内置）。" +
                    "轻量分析也可 run_shell env=linux。",
            ),
            ProbeHint(
                Regex("""(?i)((command\s+-v|which|type)\s+(python3?|pip3?)\b|python3?\s+--?version)"""),
                "[KAI·指路] Android shell 里没有 python3：写脚本/解析数据用 run_shell env=linux" +
                    "（内置 Ubuntu，python3/pip 可用），别再探测。",
            ),
            ProbeHint(
                Regex("""(?i)((command\s+-v|which|type)\s+(gcc|g\+\+|clang\+{0,2}|ndk-build)\b|(gcc|clang)\s+--?version)"""),
                "[KAI·指路] Android shell 没有 gcc/clang/ndk-build：" +
                    "① aarch64 .so/可执行文件用云端 cloud_run 的 native 编译（固定安全参数）；" +
                    "② APK 构建用 android_build 工具；③ 轻量编译用 run_shell env=linux。",
            ),
            ProbeHint(
                Regex("""(?i)((command\s+-v|which|type)\s+(node|npm|npx|yarn|pnpm)\b|(node|npm)\s+-?-?v(?:ersion)?\b|\bfind\b[^;&|]{0,80}node)"""),
                "[KAI·指路] node/npm 不在 Android shell：用 run_shell env=linux（内置 Ubuntu + Node 22 宿主）。",
            ),
        )

        /** 首个命中的指路提示（用于结果尾部追加；env=linux 的命令不查——那里工具是真的）。 */
        internal fun probeHintFor(command: String): String? =
            PROBE_HINTS.firstOrNull { it.pattern.containsMatchIn(command) }?.hint

        /**
         * tcpdump **实际使用**指路（2026-11-18 插件遵循实测）：AI 有 tcpdump 可用时
         * 会无视插件/提示词教的 capture_workbench，用 tcpdump 抓完再手写 python 解析——
         * 然后 Android shell 没 python3 摔坑、内置 Linux 冷启动又卡几分钟。一条工作台
         * 命令 30 秒能完的任务实测跑了 6 分钟没完。在它成功用 tcpdump 的**当场**把
         * 后面的路一起指了（HTTPS 明文/HAR 用工作台；pcap 解析用 env=linux）。
         * 只匹配命令位置的 tcpdump（行首或 ;/|/&/( 之后），参数里的 tcpdump 不误伤。
         */
        private val TCPDUMP_USE = Regex(
            """(?i)(?:^|[;&|()`'\n])\s*(?:sudo\s+)?(?:["']\s*)?tcpdump\b""",
        )

        internal fun tcpdumpUseHint(command: String): String? =
            if (TCPDUMP_USE.containsMatchIn(command)) {
                "[KAI·指路] tcpdump 只能拿到加密流量概况；要看 HTTPS 明文/导出 HAR 用 " +
                    "capture_workbench 工作台（mitmproxy，一步到位）。解析 pcap 的 python3 " +
                    "在 Android shell 里没有——用 run_shell env=linux 跑。"
            } else {
                null
            }

        /**
         * 逐行 diff 的规模上限（LCS 的"格子数"）。
         *
         * SimpleDiff 的 LCS 会分配 (n+1)×(m+1) 个 int：512KB 的文件约 15000 行，
         * 单次比对就是约 858MB —— 手机上必然 OOM。而且它有闸门的只有 unifiedDiff()，
         * **stat() 没有**，调用点又是先调 stat()。所以在这里统一按格子数封顶。
         * 约 16MB 的 int 数组；2000×2000 行覆盖正常代码文件绰绰有余。
         */
        private const val DIFF_MAX_CELLS = 4_000_000L

        /** 检查点只保底（防止写坏无法回退），不是归档：超过就明确告知未留，不悄悄吃掉几 GB。 */
        private const val CHECKPOINT_MAX_BYTES = 4L * 1024 * 1024

        /**
         * 长任务的默认超时。
         *
         * 真机性能报告（2026-10-19）：模型经常忘填 timeout_ms，60s 默认会把构建/安装/克隆
         * 拦腰砍断，然后浪费一次模型往返再重跑。这里对"明显慢"的命令抬到 180s；
         * 模型显式传 timeout_ms 时仍以它为准（上限 300s 不变）。
         */

        internal fun defaultTimeoutMs(command: String): Int {
            val slow = Regex(
                "(?i)(gradle|assemble|:app:test|clang\\+?|g\\+\\+|gcc|cmake|ninja|ndk-build|" +
                    "make\\b|pip3? install|apt(-get)? install|git clone|tar\\b|unzip\\b|aapt2|apksigner|ffmpeg|jadx)",
            )
            return if (slow.containsMatchIn(command)) 180_000 else 60_000
        }

        // ------------------------------------------------------------ 目录扫描守卫（成本修复 2026-11-08）

        /**
         * du/find 出现在**命令位置**（行首或 `;`/`|`/`&`/`(` 之后，可带 sudo/busybox 前缀）。
         *
         * 为什么不直接 `\b(du|find)\b`：`grep -rn du /sdcard/project`、`cat find.txt` 里的
         * "du/find" 只是参数/文件名，按关键词一刀切会把正常命令误夹到 20s（反而更慢）。
         */
        private val SCAN_COMMAND = Regex(
            """(?i)(?:^|[;&|()`\n])\s*(?:sudo\s+)?(?:busybox\s+|toybox\s+)?(?:du|find)\b""",
        )

        /** find 的 `-exec`/`-execdir`：会逐文件执行子命令，同属高耗时扫描。 */
        private val SCAN_EXEC = Regex("""(?<![\w-])-(?:exec|execdir)\b""")

        /** 共享存储路径（guest 里稳定入口是 /sdcard；/storage/emulated 是宿主形态）。 */
        private val SHARED_STORAGE_PATH = Regex("""/sdcard|/storage/emulated|/storage/self""")

        /**
         * 纯函数：这条命令是否需要"目录扫描超时守卫"。
         *
         * 命中条件：命令位置有 du/find，且（扫的是共享存储 或 带 -exec/-execdir）。
         * 只用于**缩短 timeout**（[clampScanTimeout]），不拦命令、不改命令语义。
         */
        internal fun needScanGuard(command: String): Boolean {
            val cmd = command.trim()
            if (cmd.isEmpty()) return false
            if (!SCAN_COMMAND.containsMatchIn(cmd)) return false
            return SHARED_STORAGE_PATH.containsMatchIn(cmd) || SCAN_EXEC.containsMatchIn(cmd)
        }

        /**
         * 纯函数：命中扫描守卫时把本次 timeout 夹到 [SCAN_GUARD_TIMEOUT_MS]。
         * 只会缩短、不会放宽（模型显式给的更小 timeout 仍然优先）。
         */
        internal fun clampScanTimeout(requestedMs: Long, command: String): Long =
            if (needScanGuard(command)) minOf(requestedMs, SCAN_GUARD_TIMEOUT_MS) else requestedMs

        /**
         * 纯函数：run_shell 结果封顶 —— 首 2/3 + 尾 1/3。
         *
         * 为什么保留尾部：退出码/报错/最后几行结果通常在尾部（同 util.headTailClip 的理由）；
         * 为什么封顶：见 [MAX_OUTPUT_CHARS]；落盘全文机制（AgentLoop.boundToolOutput）不变。
         */
        internal fun capShellOutput(output: String, maxChars: Int = MAX_OUTPUT_CHARS): String {
            if (maxChars <= 0 || output.length <= maxChars) return output
            val head = (maxChars * 2 / 3).coerceAtLeast(1)
            val tail = (maxChars / 3).coerceAtLeast(1)
            return headTailClip(output, head, tail) +
                "\n…（已截断：原输出 " + output.length + " 字符，只保留首尾；可用 head/tail/grep 缩小范围，" +
                "或把输出重定向到文件后用 read_file 读全文）"
        }

        // ------------------------------------------------------------ 内置 Linux 的 guest 路径（审计 P0-2）

        /**
         * guest 里**直接存在**的目录前缀（LinuxEnv 的 `-b` 绑定目录 + rootfs 自带目录）。
         * 注意 `/storage` 不在其中：真机 guest 里 `ls /storage` → Permission denied，
         * 只有 `/sdcard` 是稳定入口（审计 P0-2 的真机证据）。
         */
        private val GUEST_VISIBLE_PREFIXES = listOf(
            "/sdcard",
            "/kai",
            "/data/local/tmp",
            "/root",
            "/home",
            "/tmp",
        )

        /**
         * 宿主路径 → 内置 Linux（PRoot guest）等价路径（纯函数，审计 P0-2）。
         *
         * 默认工作区是 `/storage/emulated/0/KAI/sessions/<id>`（KaiHome.sessionPath），
         * 而 guest 里 `/storage` 不可靠。不翻译的话每条 `env=linux` 命令都死在
         * `cd /storage/emulated/0/...: No such file or directory`（真机 6 条失败样本）。
         *
         * @return guest 路径；映射不了返回 null（调用方应**跳过 cd**，让 guest 用默认目录）
         */
        internal fun toGuestPath(host: String): String? {
            val p = host.trim()
            if (p.isEmpty()) return null
            // App 私有目录在 guest 里挂载为 /kai（LinuxEnv: -b filesDir:/kai）：
            // 家目录/检查点/临时产物这类宿主私有路径也能在 guest 里 cd 到等价位置（复审 P2）。
            for (prefix in APP_FILES_DIR_PREFIXES) {
                if (p == prefix) return "/kai"
                if (p.startsWith(prefix + "/")) return "/kai/" + p.removePrefix(prefix + "/")
            }
            val guest = when {
                p == "/storage/emulated/0" -> "/sdcard"
                p.startsWith("/storage/emulated/0/") -> "/sdcard/" + p.removePrefix("/storage/emulated/0/")
                p == "/storage/self/primary" -> "/sdcard"
                p.startsWith("/storage/self/primary/") -> "/sdcard/" + p.removePrefix("/storage/self/primary/")
                p == "/sdcard" || p.startsWith("/sdcard/") -> p
                else -> return null
            }
            return guest.trimEnd('/').ifEmpty { "/sdcard" }
        }

        /**
         * 给需要 execLinux 的**工具**用的路径解析：宿主路径先翻译成 guest 路径，
         * 已经是 guest 可见路径（/sdcard、/kai、/data/local/tmp、/root…）就原样用。
         * 返回 null 表示无法映射（调用方必须报错，不能把宿主路径塞进 guest 脚本）。
         */
        fun guestPathForExec(host: String): String? =
            toGuestPath(host) ?: guestVisiblePath(host)

        /**
         * workdir 能否在 guest 里直接用：能映射就返回映射结果；本来就是 guest 目录（/sdcard、
         * /kai、/root、/tmp…）就原样返回；都不行返回 null → 调用方不 cd。
         */
        internal fun guestVisiblePath(path: String): String? {
            val p = path.trim()
            if (p.isEmpty()) return null
            toGuestPath(p)?.let { return it }
            val trimmed = p.trimEnd('/').ifEmpty { return null }
            return trimmed.takeIf { candidate ->
                GUEST_VISIBLE_PREFIXES.any { prefix -> candidate == prefix || candidate.startsWith("$prefix/") }
            }
        }

        /**
         * 改写命令文本里**显式出现**的宿主共享存储路径（`cd /storage/emulated/0/...`、
         * `tar -czf /storage/emulated/0/a.tgz` 等）。只替换两个已知前缀，不做正则猜测。
         */
        internal fun rewriteGuestPaths(command: String): String {
            var out = command
            for (prefix in listOf("/storage/self/primary", "/storage/emulated/0")) {
                // 前缀后必须是路径分隔符/空白/引号/结尾，避免误伤 /storage/emulated/01 这种名字
                out = Regex(Regex.escape(prefix) + """(?=/|\s|$|['";&|)])""").replace(out, "/sdcard")
            }
            // App 私有目录等价于 guest 的 /kai（e.g. 工具输出全文落盘路径 /data/user/0/.../files/session-outputs/ 被模型带进 env=linux 命令）
            for (prefix in APP_FILES_DIR_PREFIXES) {
                out = Regex(Regex.escape(prefix) + """(?=/|\s|$|['";&|)])""").replace(out, "/kai")
            }
            return out
        }

        /**
         * 组装 `env=linux` 的最终命令：workdir 走 guest 路径映射（映射不到不 cd）+ 命令内
         * 的 /storage/... 显式路径一并改写。抽成纯函数是为了锁住"argv 里不能再出现
         * /storage/emulated 的 cd"这条契约（审计 P0-2 单测要求）。
         */
        internal fun linuxCommand(workdir: String, command: String): String {
            val cdTarget = guestVisiblePath(workdir)
            val body = rewriteGuestPaths(command)
            return if (cdTarget.isNullOrEmpty()) body else "cd " + shQuote(cdTarget) + " && " + body
        }

        /**
         * 自动生成给用户看的 impact（复审 P0-4④）。
         *
         * 以前 run_shell 缺 impact 会被直接打回模型（真机 6 次回弹、每次多一轮往返）。
         * 现在由客户端按"命令 + 风险评估 + 解析出的写入目标"生成**事实性**说明；
         * 模型只有在 SEVERE 高危操作时才需要自己补充说明（见 RunShellTool）。
         * 纯函数，可单测。
         */
        internal fun describeImpact(
            command: String,
            workdir: String?,
            assessment: CommandRisk.Assessment,
        ): String {
            val targets = runCatching { CommandRisk.targetPaths(command, workdir) }.getOrDefault(emptyList())
            val oneLine = command.replace(Regex("\\s+"), " ").trim()
            val sb = StringBuilder("客户端自动生成的影响说明：")
            sb.append("执行「").append(oneLine.take(120)).append("」")
            if (targets.isNotEmpty()) {
                sb.append("；将写入/覆盖：").append(targets.take(6).joinToString("、"))
                if (targets.size > 6) sb.append(" 等 ").append(targets.size).append(" 个路径")
            }
            sb.append("；风险：").append(assessment.reason.ifBlank { assessment.level.name })
            if (assessment.irreversible) sb.append("（不可逆）")
            if (!workdir.isNullOrBlank()) sb.append("；工作目录：").append(workdir)
            sb.append("。")
            return sb.toString()
        }

        /** 单引号安全引用（companion 版：纯函数，供 guest 命令/单测使用）。 */
        internal fun shQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

        // ------------------------------------------------------------ SEC-01：敏感 root 读取（审计 P0-8）

        /** 本 App 私有目录：文件工具读自己（检查点/工具箱/会话文件）不算"其它应用数据"。 */
        private val APP_PRIVATE_PREFIXES = listOf(
            "/data/data/com.KAI.ai",
            "/data/user/0/com.KAI.ai",
            "/data/user_de/0/com.KAI.ai",
        )

        /** App `filesDir` 的宿主形态（guest 里挂到 /kai）：/data/data/... 与 /data/user/0/... 是同一目录。 */
        private val APP_FILES_DIR_PREFIXES = listOf(
            "/data/user/0/com.KAI.ai/files",
            "/data/data/com.KAI.ai/files",
        )

        /**
         * `/proc/<pid>/root`、`/proc/self/root`、`/proc/<pid>/cwd` 这类"根重定向别名"：
         * `/proc/1/root/data/data/com.x` 实际就是 `/data/data/com.x`。
         *
         * 不剥别名的话敏感路径判定会被绕过（复审 P1-5）：`isSensitiveRootPath` 只认 /data 前缀，
         * 而 app uid 对 /proc/1/root 的 canonicalPath 解析通常会失败（ptrace 限制）→ 回退原字符
         * → 判定为"不敏感" → read_file 的 root 兜底就会静默读其它 App 私有数据。
         */
        private val PROC_ROOT_ALIAS = Regex("""^/proc/(?:self|thread-self|[0-9]+)/(?:root|cwd)(/.*)?$""")

        /**
         * 文件工具的**目标路径**是否属于"要 root 才能读、且读的不是自己"的敏感区（审计 P0-8 / SEC-01）。
         *
         * 供 `ToolRegistry.riskGate` 使用：命中时把 read_file/list_dir/search_files 强制升到
         * HIGH 审批（文案："将以 root 读取其它应用数据"）。文件工具本身的行为**不变**——
         * 这里只提供判定，不拦截（真正的硬拦留给审批层）。
         *
         * 纯逻辑、不碰 Context/文件系统：[path] 先做字符串级归一化（折叠 `//`、`/./`、`/../`），
         * 因为 `/data/../data/data/com.tencent.mm` 与 `//data//data/...` 都是同一个目录。
         *
         * @param workspace 当前任务工作区；落在工作区里的路径不算敏感（默认取本线程的 WorkspaceHolder）
         * @return true = 落在 `/data` 及其子目录（含 `/data` 本身）且不是本 App、不是工作区、不是 /sdcard
         */
        fun isSensitiveRootPath(path: String, workspace: String? = WorkspaceHolder.workspace): Boolean {
            val normalized = normalizeRootPath(path) ?: return false
            if (normalized != "/data" && !normalized.startsWith("/data/")) return false
            // /data/local/tmp 是 shell / 工具链的**共享暂存区**（frida/aapt2/临时产物），
            // 不是"其它 App 私有数据"：读它不该按跨应用隐私审批（复审 P2）。
            if (normalized == "/data/local/tmp" || normalized.startsWith("/data/local/tmp/")) return false
            if (APP_PRIVATE_PREFIXES.any { normalized == it || normalized.startsWith("$it/") }) return false
            val ws = normalizeRootPath(workspace)
            if (!ws.isNullOrEmpty() && (normalized == ws || normalized.startsWith("$ws/"))) return false
            return true
        }

        /**
         * 绝对路径的字符串级归一化（`//`、`.`、`..`）+ **根重定向别名剥离**（复审 P1-5）。
         *
         * `/proc/<pid>/root/...`、`/proc/self/root/...`、`/proc/<pid>/cwd/...` 归一化成其真实根路径，
         * 循环剥离以覆盖嵌套别名（如 `/proc/1/root/proc/self/root/data/...`）。
         * 普通 `/proc/net/tcp` 这类不受影响。
         */
        internal fun normalizeRootPath(raw: String?): String? {
            var trimmed = raw?.trim()?.replace('\\', '/') ?: return null
            if (!trimmed.startsWith("/")) return null
            var guard = 0
            while (guard++ < 8) {
                val match = PROC_ROOT_ALIAS.matchEntire(trimmed) ?: break
                trimmed = match.groupValues.getOrNull(1).orEmpty().ifEmpty { "/" }
                if (!trimmed.startsWith("/")) trimmed = "/$trimmed"
            }
            val segments = ArrayList<String>()
            trimmed.split('/').forEach { seg ->
                when (seg) {
                    "", "." -> Unit
                    ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.size - 1)
                    else -> segments.add(seg)
                }
            }
            return "/" + segments.joinToString("/")
        }
    }

    /**
     * 默认工作目录：会话工作区 > 本会话的 KAI 家目录。
     * 没设工作区时不再用 /sdcard 根目录——用户反馈"文件到处乱生成"的根因就在这里。
     */
    private fun defaultWorkdir(): String =
        WorkspaceHolder.workspace ?: KaiHome.sessionPath(context, RunContextHolder.conversationId)

    /**
     * 用**可以量化**的话描述"覆盖这个文件会变成什么样"。
     *
     * 用户明确要求：申请权限时要看到真实影响，不要"可能覆盖文件"这种套话。
     * 覆盖文件的影响恰好是能算的：增删几行、变大还是变小。
     * 行数太大时不做逐行比对（那是 O(n×m) 的 diff），只用字节数说清方向。
     */
    private fun describeOverwrite(file: File, newContent: String): String {
        val oldBytes = file.length()
        val newBytes = newContent.toByteArray().size
        val dir = if (newBytes >= oldBytes) "变大" else "变小"
        val sizeText = "体积 " + oldBytes + " → " + newBytes + " 字节（" + dir + " " + kotlin.math.abs(newBytes - oldBytes) + "）"
        val oldText = runCatching { file.readText() }.getOrNull()
            ?: return "$sizeText。原内容会被整体替换，旧内容不再保留（除非之前有备份）。"
        val oldLines = oldText.lines()
        val newLines = newContent.lines()
        if (oldLines.size > 400 || newLines.size > 400) {
            return "$sizeText；行数 " + oldLines.size + " → " + newLines.size +
                "。原内容会被整体替换，旧内容不再保留（除非之前有备份）。"
        }
        // 小文件：逐行集合比较（不是 diff，只是"哪些行新增/消失"的量化）
        val oldSet = oldLines.toHashSet()
        val newSet = newLines.toHashSet()
        val added = newLines.count { it !in oldSet }
        val removed = oldLines.count { it !in newSet }
        val unchanged = newLines.size - added
        return "$sizeText；共 " + newLines.size + " 行，其中 **" + added + " 行是新增**、" +
            removed + " 行会消失、" + unchanged + " 行保持原样。" +
            "原文件内容会被整体替换，旧内容不再保留（除非之前有备份）。"
    }

    /**
     * 把工具参数里的路径解析成绝对路径：
     * - 绝对路径（/ 开头）原样使用；
     * - `~` 视为 KAI 家目录根（通常是 /sdcard/KAI）；
     * - 相对路径（如 `.`、`src/main.kt`）拼接到当前工作区；没有工作区时拼到本会话家目录。
     *
     * 这样「列出当前目录」这类相对路径请求才能正确落在会话工作区，而不是进程根目录。
     */
    private fun resolvePath(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return defaultWorkdir()
        if (trimmed == "." || trimmed == "./") return defaultWorkdir()
        if (trimmed.startsWith("/")) return trimmed
        if (trimmed.startsWith("~")) return trimmed.replaceFirst("~", KaiHome.base(context).absolutePath)
        val base = defaultWorkdir().trimEnd('/')
        return "$base/$trimmed"
    }

    fun all(): List<AgentTool> = listOf(
        RunShellTool(),
        ReadFileTool(),
        WriteFileTool(),
        EditFileTool(),
        ApplyDraftTool(),
        ListDirTool(),
        SearchFilesTool(),
        EnvProbeTool(),
    )

    // ---------------------------------------------------------------- 检查点（P1-7）

    /** 检查点结果：给模型看的说明 + 备份文件路径（任务级回滚清单要用它）。 */
    private data class CheckpointBackup(val note: String, val backupPath: String?)

    /** 拒绝文案 + 用户附言（有的话）：让模型知道为什么被拒、该怎么改，而不是盲目重试。 */
    private fun withRejectNote(base: String): String {
        val note = approval.consumeRejectNote()
        return if (note.isNullOrBlank()) {
            base
        } else {
            base + "\n用户的补充说明：" + note + "\n请按这个说明调整方案，不要重复同样的调用。"
        }
    }

    /**
     * 覆盖已有文件前，把旧内容复制到 files/checkpoints/<会话>/<消息>/<文件名>（P1-7）。
     *
     * 为什么放在工具层而不是靠模型自觉 cp：真机事故的教训是"模型说了备份但没做"。
     * 检查点由工具在写之前**强制**完成，结果里给出路径——这是可验证的承诺，
     * 不是提示词里的要求。
     *
     * @return 给模型的说明 + 备份路径；失败时 backupPath 为 null，说明里如实写原因
     */
    private suspend fun saveCheckpoint(file: File): CheckpointBackup {
        val convPart = RunContextHolder.conversationId?.toString() ?: "unknown"
        val msgPart = RunContextHolder.messageId?.toString()
            ?: java.text.SimpleDateFormat("HHmmss", java.util.Locale.US).format(java.util.Date())
        if (file.length() > CHECKPOINT_MAX_BYTES) {
            return CheckpointBackup("（原文件 ${humanBytes(file.length())} 超过 4MB，未留检查点）", null)
        }
        val dir = File(File(File(context.filesDir, "checkpoints"), convPart), msgPart)
        val target = EditSupport.uniqueCheckpointFile(dir, file.name)
        val copied = runCatching {
            dir.mkdirs()
            file.copyTo(target, overwrite = false)
            true
        }.getOrDefault(false)
        if (copied) {
            return CheckpointBackup(
                "已留检查点：${target.absolutePath}（覆盖前的原内容，改坏了可从这里恢复）",
                target.absolutePath,
            )
        }
        // 直读不了（其他应用私有目录）：有 root 就用 cp 兜底——检查点比"读不到"重要
        if (shell.hasRoot()) {
            val res = shell.exec(
                "mkdir -p ${shq(dir.absolutePath)} && cp -f ${shq(file.absolutePath)} ${shq(target.absolutePath)}",
                asRoot = true,
                timeoutMs = 20_000,
            )
            if (res.ok && target.isFile) {
                return CheckpointBackup(
                    "已留检查点：${target.absolutePath}（覆盖前的原内容，改坏了可从这里恢复）",
                    target.absolutePath,
                )
            }
        }
        return CheckpointBackup("（未能留检查点：无法复制原文件，覆盖后旧内容不留）", null)
    }

    /**
     * 写入 + diff 摘要（write_file 与 edit_file 共用）。
     *
     * 复制粘贴两份写逻辑很危险：审批、检查点、diff 展示三条行为线必须**完全一致**，
     * 否则哪天修了其中一条，另一条会悄悄退化。
     */
    private suspend fun writeWithDiff(
        path: String,
        content: String,
        oldContent: String?,
        checkpointNote: String?,
        /** 结果头一行（write_file 是「已写入」，edit_file 是「已编辑（替换 N 处）」）。 */
        header: String = "已写入 $path",
    ): ToolResult {
        val file = File(path)
        // 先尝试直接写
        val directOk = try {
            file.parentFile?.mkdirs()
            file.writeText(content, Charsets.UTF_8)
            true
        } catch (t: Throwable) {
            false
        }
        var viaRoot = false
        if (!directOk) {
            // 回退：base64 经 shell 写入（root 可写任意路径）
            if (!shell.hasRoot()) {
                PermissionRequestNotice.request(PermissionKind.FILE_ACCESS, "任务需要写入文件，但当前没有「所有文件访问」权限。")
                return ToolResult.error("写入失败：$path 权限不足。可授予「所有文件访问」或 root 后重试。")
            }
            val b64 = android.util.Base64.encodeToString(content.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
            val result = shell.exec(
                // 2026-11-08 真机根因：root 写出的文件属主是 root/0600，App 进程自己读不到
                // （preview_html 因此"超时"，模型误以为 WebView 坏了）。写完立刻 chmod 644，
                // 让 App 与用户都能读；这一步失败不影响写入结果本身。
                "mkdir -p ${shq(file.parent ?: "/sdcard")} && echo '$b64' | base64 -d > ${shq(path)}; chmod 644 ${shq(path)} 2>/dev/null || true",
                asRoot = true,
                timeoutMs = 30_000,
            )
            if (!result.ok) return ToolResult.error("写入失败：${result.summary()}")
            viaRoot = true
        }

        val newLines = content.lines()
        val diffSummary = if (oldContent != null) {
            val oldLines = oldContent.lines()
            // ⚠️ 先判预算再算 diff。SimpleDiff 的 LCS 会分配 (n+1)×(m+1) 个 int，
            // 而它有大小闸门的只有 unifiedDiff()、**stat() 没有** —— 一个 512KB 的文件
            // （约 15000 行）单在 stat() 里就要分配约 858MB，手机上直接 OOM。
            // 这里统一按"格子数"封顶，超了就只报行数增减（不给逐行 diff），绝不硬算。
            val cells = (oldLines.size.toLong() + 1) * (newLines.size.toLong() + 1)
            val affordable = cells <= DIFF_MAX_CELLS
            val diff = if (affordable) com.mobileagent.util.SimpleDiff.unifiedDiff(oldLines, newLines) else null
            val stat = if (affordable) {
                com.mobileagent.util.SimpleDiff.stat(oldLines, newLines)
            } else {
                // 廉价近似：不做 LCS 也不分配大数组，只按行数差给个量级
                val delta = newLines.size - oldLines.size
                com.mobileagent.util.SimpleDiff.Stat(
                    added = if (delta > 0) delta else 0,
                    removed = if (delta < 0) -delta else 0,
                )
            }
            "\n改动：+${stat.added} 行 / -${stat.removed} 行" + when {
                !affordable -> "（文件过大，仅粗略统计，未逐行比对）"
                diff == null -> "（文件过大，仅显示统计）"
                else -> {
                    val body = diff.joinToString("\n")
                    "\n```diff\n$body\n```"
                }
            }
        } else {
            "\n新文件：+${newLines.size} 行"
        }
        val via = if (viaRoot) {
            // 2026-11-08：root 写出的文件 App 可能直读不到（/storage/emulated 常见），
            // 明确告诉模型后续读取/预览会走 root 兜底，避免它误判"文件不存在"。
            val appReadable = runCatching { File(path).canRead() }.getOrDefault(false)
            if (appReadable) "（经 root）"
            else "（经 root；App 直读不可用，read_file/preview_html 会自动走 root 兜底）"
        } else ""
        val checkpoint = checkpointNote?.let { "\n$it" } ?: ""
        return ToolResult.ok("$header（${content.toByteArray().size} 字节）$via$checkpoint$diffSummary")
    }

    // ---------------------------------------------------------------- run_shell

    inner class RunShellTool : AgentTool, com.mobileagent.tools.StreamedAgentTool {
        override val name = "run_shell"
        // 2026-10-28 迁移：完整说明（用法/路径/超时/root 边界）已搬到云端内容包，
        // 本地只留这一句兜底；云端拿不到时模型仍能按参数名使用本工具。
        override val description =
            "在手机上执行 shell 命令。"
        override val parameters = schemaObject(
            properties = mapOf(
                "command" to prop("string"),
                "workdir" to prop("string"),
                "timeout_ms" to prop("integer"),
                "as_root" to prop("boolean"),
                "env" to prop("string"),
                // 用户明确要求：申请执行权限时必须让他看懂"会变成什么样"。
                // 复审 P0-4④ 起：普通危险命令的 impact 由客户端按命令/风险评估自动生成；
                // 只有 SEVERE/不可逆操作才强制模型自己写（客户端生成不了"意图"）。
                "impact" to prop("string"),
            ),
            required = listOf("command"),
        )
        override val risk = ToolRisk.HIGH

        override suspend fun execute(args: JsonObject): ToolResult = executeWithStream(args) { }

        /**
         * 流式执行：stdout 增量经 [onOutput] 推给 UI（工具卡实时显示），
         * 命令结束后仍返回完整结果。
         */
        override suspend fun executeWithStream(
            args: JsonObject,
            onOutput: suspend (String) -> Unit,
        ): ToolResult {
            val command = args.str("command")?.takeIf { it.isNotBlank() }
                ?: return ToolResult.error("缺少 command 参数")
            val workdir = args.str("workdir")?.trim()?.takeIf { it.isNotEmpty() } ?: defaultWorkdir()
            // 目录全量扫描守卫（2026-11-08 成本修复）：du/find 扫共享存储或带 -exec 时把 timeout 夹到 20s。
            // 真机实测一次 du 全量扫描吃满 120s 被 kill —— 这一轮对用户没有产出，只是白等。
            val scanGuarded = ShellTools.needScanGuard(command)
            val timeout = ShellTools.clampScanTimeout(
                (args.int("timeout_ms") ?: defaultTimeoutMs(command)).coerceIn(1_000, 300_000).toLong(),
                command,
            )
            // 安全审计（2026-10）：不再默认 root —— 特权等级必须与命令性质匹配，
            // 只读的 cat/ls 不该顺带获得 root。需要 root 时由模型显式传 as_root=true。
            val asRoot = args.bool("as_root") ?: false
            val useLinux = args.str("env")?.trim()?.equals("linux", ignoreCase = true) == true

            // 硬拦：权限规则/记忆/审计日志只允许界面或用户手动修改。
            // 以前只有 write_file/edit_file 保护，shell 用 python/truncate 等写法可以绕过去（审计 P0-4）。
            if (CommandRisk.isProtectedPathWrite(command)) {
                return ToolResult.error(
                    "受保护文件：permissions.txt / 经验记忆 / 审计日志 不能被 shell 修改。" +
                        "如果确实需要变更，请让用户在 App 内操作。",
                )
            }

            // 按当前权限模式决定是否需要用户确认。
            // workdir 参与风险判定（审计 P0-9）：相对写入目标要按 workdir 拼绝对路径，
            // 才能识别 `workdir=…/files/bin` + `cp payload .` 这类真实劫持写法。
            val rawAssessment = CommandRisk.assess(command, workdir)
            // root 读取其它 App 私有数据/系统目录：即使命令本身只读，也升到"要问一次"，
            // 避免静默批量读取聊天记录/token（审计 P0-3）。
            val assessment = if (asRoot && rawAssessment.level == CommandRisk.RiskLevel.SAFE &&
                CommandRisk.touchesSensitiveData(command)
            ) {
                CommandRisk.Assessment(
                    CommandRisk.RiskLevel.DANGEROUS,
                    "以 root 访问其它应用私有数据或系统目录",
                )
            } else {
                rawAssessment
            }
            val mode = runCatching { settings.currentApprovalMode() }
                .getOrDefault(com.mobileagent.tools.ApprovalMode.ASK)
            // ① 用户规则最优先：deny 直接不执行，allow 直接放行（不再打扰）。
            //    规则表存在的意义就是这个 —— 常干的事同意一次就够了，而不是每次都问。
            val rule = com.mobileagent.tools.RuleGate.check(context, name, command)
            if (rule == com.mobileagent.tools.RuleGate.Outcome.Denied) {
                return ToolResult.error(
                    "这条命令被你自己的规则禁止了（files/permissions.txt 里的 deny）。不要重试，换别的做法或先问用户。",
                )
            }
            // allow 规则可跳过审批的条件（2026-11-17 从"仅单段"放宽为"逐段判定"）：
            // - 单段命令：规则命中整条即可（原语义）；
            // - 链式命令：**每一段**都要"被某条 allow 规则覆盖、或可证明只读"才放行，
            //   **不要求整条命中规则**——整条几乎总是以 cd/echo 之类开头，永远命不中前缀规则；
            //   任何一段判不了 → 照旧走风险分级问用户。防绕过语义不变
            //   （`pm list *` 仍放不了 `pm list packages; pm disable x`：第二段不安全）。
            //   动机：模型命令几乎都是链式（`cd X && python3 - <<EOF`），旧实现让
            //   「以后这类不再问」对链式永不生效——真机一个任务连问 4 次。
            val segSafe: (String) -> Boolean = { seg ->
                com.mobileagent.tools.RuleGate.check(context, name, seg) ==
                    com.mobileagent.tools.RuleGate.Outcome.Allowed ||
                    CommandRisk.segmentProvablyReadOnly(seg)
            }
            val ruleAllows = if (CommandRisk.hasChaining(command)) {
                CommandRisk.chainSegments(command).all(segSafe)
            } else {
                rule == com.mobileagent.tools.RuleGate.Outcome.Allowed
            }
            // 逆向档审批放宽（2026-11-18 用户拍板）：su 包只读侦察、工具探测循环不再问。
            // 只放"读"——写/危险/不可见载荷照旧走原判定（见 ReverseRelax 注释与测试）。
            // 实测依据：逆向任务 24 分钟被问 5 次全是探测/su 侦察；开发任务同判定 0 打断。
            val reverseLevel =
                com.mobileagent.tools.AgentRunLevelHolder.get(RunContextHolder.conversationId)
            val reverseRelaxed =
                reverseLevel == com.mobileagent.agent.AgentLevel.REVERSE &&
                    ReverseRelax.canRelax(command)
            runCatching {
                android.util.Log.d(
                    "KaiReverseRelax",
                    "conv=${RunContextHolder.conversationId} level=$reverseLevel relax=$reverseRelaxed cmd=${command.take(300)}",
                )
            }
            if (!ruleAllows && !reverseRelaxed && CommandRisk.needsApproval(assessment, mode)) {
                // 2026-10 复审 P0-4④：impact 缺失**不再打回模型**（真机 6 次回弹、每次多一轮往返）。
                // 客户端用 CommandRisk 的解析结果自动生成事实性说明；只有 SEVERE 高危操作才要求
                // 模型必须自己说明「为什么做、同意后会怎样」（这类卡片用户需要模型的意图，不是模板）。
                val modelImpact = args.str("impact")?.trim().orEmpty()
                if (modelImpact.isBlank() && assessment.level == CommandRisk.RiskLevel.SEVERE) {
                    return ToolResult.error(
                        "这次调用是 SEVERE 高危/不可逆操作，必须由你说明 impact 后**重新发起这次调用**：" +
                            "① 为什么现在要做这一步（当前卡在哪、不做会怎样）；② 动手后具体会变成什么样（哪些路径/文件、能否撤销、有没有数据损失）。" +
                            "用具体的话，别写「可能改动数据」这种模板话术。",
                    )
                }
                val impact = modelImpact.ifBlank { ShellTools.describeImpact(command, workdir, assessment) }
                val allowed = approval.requestApproval(
                    toolName = name,
                    summary = command,
                    reason = assessment.reason,
                    // 不加统一的"（不可撤销）"后缀：SEVERE 里也有可恢复的（pm disable 能 enable、
                    // reboot 能重启回来），一刀切会和模型自己写的"能否撤销"打架。
                    // 可恢复性由 impact 交代（提示词已要求写清），检查器只负责给出风险原因。
                    ifApproved = impact,
                    // 拒绝后的说明由界面统一给（"任务停在这一步"），这里不再塞第二段长文
                    ifRejected = "",
                    rememberRule = "allow " + name + " " +
                        com.mobileagent.tools.PermissionRules.suggestPattern(name, command),
                    onRemember = { com.mobileagent.tools.RuleGate.rememberAllow(context, name, command) },
                )
                if (!allowed) {
                    return ToolResult.error(
                        withRejectNote(
                            "用户拒绝执行该命令（原因：" + assessment.reason + "）。不要重试同一命令；" +
                                "可以换用非破坏性的方式，或先询问用户。",
                        ),
                    )
                }
            }
            // env=linux 时 workdir 与命令里的显式 /storage/... 都翻译成 guest 路径（审计 P0-2）：
            // guest 里没有 /storage/emulated/0，直接 cd 会 No such file or directory；
            // 翻译不出来就**不 cd**，让 guest 用自己的默认目录，而不是让整条命令死掉。
            val full = if (useLinux) {
                ShellTools.linuxCommand(workdir, command)
            } else {
                buildString {
                    if (workdir.isNotEmpty()) append("cd ").append(shq(workdir)).append(" && ")
                    append(command)
                }
            }
            // 注册输出缓冲 → 轮询协程把新增输出推给 UI → 执行 → 注销
            val seq = shell.beginCommand()
            val pollScope = kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob(),
            )
            val poller = pollScope.launch {
                var sent = 0
                while (isActive) {
                    val snap = shell.snapshot(seq)
                    if (snap.length > sent) {
                        onOutput(snap.substring(sent))
                        sent = snap.length
                    }
                    delay(300)
                }
            }
            val result = try {
                if (useLinux) {
                    shell.execLinux(full, timeoutMs = timeout, outputSeq = seq)
                } else {
                    shell.exec(full, asRoot = asRoot, timeoutMs = timeout, outputSeq = seq)
                }
            } finally {
                poller.cancel()
                shell.endCommand(seq)
            }
            val output = buildString {
                append("exit=").append(result.exitCode)
                if (result.timedOut) {
                    append("（超时 ").append(timeout).append("ms 已终止）")
                    // 命中扫描守卫时给出可执行的改法：模型最常见的浪费是"原命令再试一次"。
                    if (scanGuarded) append('\n').append(ShellTools.SCAN_TIMEOUT_HINT)
                }
                append('\n')
                if (result.stdout.isNotBlank()) append(result.stdout.trim())
                if (result.stderr.isNotBlank()) {
                    if (result.stdout.isNotBlank()) append('\n')
                    append("[stderr]\n").append(result.stderr.trim())
                }
                if (result.stdout.isBlank() && result.stderr.isBlank()) append("(无输出)")
            }
            // 首 2/3 + 尾 1/3 封顶（退出码/报错在尾部，不能只留开头）；全文落盘由 AgentLoop 兜底。
            val capped = ShellTools.capShellOutput(output, ShellTools.MAX_OUTPUT_CHARS)
            // 工具探测惯性指路（2026-11-18 深度体验实测，先 frida 后扩展全场景）：
            // AI 在 Android shell 里 command -v <工具> / 全盘 find <工具> 找了多步也
            // 想不起对应的专用工具或 env=linux——提示词提醒过但模型不看。
            // 在**错误发生的当场**把正确路塞给它（env=linux 里工具是真的，不指路）。
            // tcpdump 是另一形态：工具**真可用**时 AI 照样无视插件教的工作台自己造轮子，
            // 成功跑完 tcpdump 的当场把后续路（工作台/env=linux）一起指了。
            val guided = if (!useLinux) {
                val hint = probeHintFor(command) ?: tcpdumpUseHint(command)
                hint?.let { capped + "\n\n$it" } ?: capped
            } else {
                capped
            }
            return if (result.ok) ToolResult.ok(guided) else ToolResult.error(guided)
        }
    }

    // ---------------------------------------------------------------- read_file

    inner class ReadFileTool : AgentTool {
        override val name = "read_file"
        override val description =
            "读取文本文件内容（带行号）。"
        override val parameters = schemaObject(
            properties = mapOf(
                "path" to prop("string"),
                "offset" to prop("integer"),
                "limit" to prop("integer"),
            ),
            required = listOf("path"),
        )

        override suspend fun execute(args: JsonObject): ToolResult {
            val rawPath = args.str("path")
            val path = resolvePath(rawPath)
            val offset = (args.int("offset") ?: 1).coerceAtLeast(1)
            val limit = (args.int("limit") ?: 500).coerceIn(1, 2000)

            // 先按当前进程权限直接读
            val direct = readDirect(path, offset, limit)
            if (direct != null) return direct

            // 回退：经 shell 读取（有 root 时可读任意路径）
            if (!shell.hasRoot()) {
                PermissionRequestNotice.request(PermissionKind.FILE_ACCESS, "任务需要读取文件，但当前没有「所有文件访问」权限。")
                return ToolResult.error(
                    "无法读取 $path（权限不足）。可能原因：该路径属于其他应用或系统目录。" +
                        "可尝试：① 在「权限与引导」中授予「所有文件访问」；② 授予 root；" +
                        "③ 用户可见文件请改用 /sdcard 下的路径。",
                )
            }
            // R2-P0-01 二道断言：root 兜底前必须已有审批凭据，否则拒绝（防 `~`/别名/符号链接等绕过）
            rootReadBlocked("read_file", path)?.let { return ToolResult.error(it) }
            val quoted = shq(path)
            val result = shell.exec(
                "sed -n '${offset},${offset + limit - 1}p' $quoted",
                asRoot = true,
                timeoutMs = 30_000,
            )
            if (!result.ok) {
                return ToolResult.error("读取失败：${result.summary()}")
            }
            val body = result.stdout
            if (body.isBlank()) return ToolResult.ok("（文件为空或该行范围无内容）")
            return ToolResult.ok(numberLines(body, offset))
        }
    }

    private fun readDirect(path: String, offset: Int, limit: Int): ToolResult? {
        val file = File(path)
        if (!file.exists()) return ToolResult.error("文件不存在：$path")
        if (file.isDirectory) return ToolResult.error("$path 是目录，请用 list_dir")
        if (!file.canRead()) return null
        return try {
            val lines = file.useLines { seq -> seq.drop(offset - 1).take(limit).toList() }
            if (lines.isEmpty()) {
                ToolResult.ok("（该行范围无内容；文件共 ${file.length()} 字节）")
            } else {
                ToolResult.ok(numberLines(lines.joinToString("\n"), offset))
            }
        } catch (t: Throwable) {
            null
        }
    }

    private fun numberLines(body: String, startLine: Int): String = buildString {
        body.split('\n').forEachIndexed { index, line ->
            append((startLine + index).toString().padStart(5))
            append('\u2192')
            append(line)
            if (index < body.split('\n').size - 1) append('\n')
        }
    }

    // ---------------------------------------------------------------- write_file

    inner class WriteFileTool : AgentTool {
        override val name = "write_file"
        override val description =
            "写入文本文件内容。"
        override val parameters = schemaObject(
            properties = mapOf(
                "path" to prop("string"),
                "content" to prop("string"),
            ),
            required = listOf("path", "content"),
        )
        override val risk = ToolRisk.MEDIUM

        override suspend fun execute(args: JsonObject): ToolResult {
            val rawPath = args.str("path")
            if (rawPath.isNullOrBlank()) return ToolResult.error("缺少 path 参数")
            val path = resolvePath(rawPath)
            // 防自我提权/篡改：权限规则、记忆、审计日志只能由用户/界面改，Agent 的文件工具一律拒绝
            if (com.mobileagent.tools.ProtectedPaths.isProtected(context, path)) {
                return ToolResult.error(
                    "受保护文件：$path 不能被 KAI 修改（权限规则/记忆/审计日志）。" +
                        "需要变更请让用户在 App 内或手动操作。",
                )
            }
            val content = args.str("content") ?: return ToolResult.error("缺少 content 参数")
            val file = File(path)
            if (file.exists() && !file.isFile) return ToolResult.error("$path 不是普通文件")

            // 覆盖前抓旧内容（限 512KB），写完后生成 diff 供工具卡展示增删行
            val oldContent: String? = readExistingText(file)
            val existedBefore = file.exists()

            var checkpointBackup: CheckpointBackup? = null
            run {
                // Both new-file creation and overwrite are writes. ASK mode confirms
                // either unless an explicit path rule allows it.
                val mode = runCatching { settings.currentApprovalMode() }
                    .getOrDefault(com.mobileagent.tools.ApprovalMode.ASK)
                // 用户规则优先：写了 `allow write_file /sdcard/notes/*` 就直接写，不再打扰
                val rule = com.mobileagent.tools.RuleGate.check(context, name, path)
                if (rule == com.mobileagent.tools.RuleGate.Outcome.Denied) {
                    return ToolResult.error(
                        "这条操作被你自己的规则禁止了（" + name + "）。" +
                            "不要自己改权限规则；确实需要的话请让用户在 App 内修改。",
                    )
                }
                // bin/mcp/skills/triggers 是 Agent 会自动加载/执行的目录；工作区指令文件
                // （KAI.md/AGENTS.md/CLAUDE.md）会被自动注入 system prompt —— 写入都 = 让下一次
                // 命令/下一轮对话自动执行它。即使是「自动审核」也要问一次（审计 P0-2 / SEC-04 / SEC-05）。
                val autoLoaded = com.mobileagent.tools.ProtectedPaths.isAutoLoadedPath(context, path) ||
                    com.mobileagent.tools.ProtectedPaths.isWorkspaceInstructionPath(
                        WorkspaceHolder.workspace?.let { java.io.File(it) },
                        path,
                    )
                if ((mode == com.mobileagent.tools.ApprovalMode.ASK ||
                        (autoLoaded && mode != com.mobileagent.tools.ApprovalMode.YOLO)) &&
                    rule != com.mobileagent.tools.RuleGate.Outcome.Allowed
                ) {
                    val allowed = approval.requestApproval(
                        toolName = name,
                        summary = if (file.exists()) {
                            "${path}（${file.length()} → ${content.toByteArray().size} 字节）"
                        } else {
                            "$path（新建，${content.toByteArray().size} 字节）"
                        },
                        reason = if (autoLoaded) {
                            "写入 KAI 自动加载/执行目录或工作区指令文件（bin/mcp/skills/triggers、" +
                                "KAI.md/AGENTS.md）：内容会被后续命令或提示词自动使用"
                        } else if (file.exists()) {
                            "覆盖已存在的文件"
                        } else {
                            "新建文件"
                        },
                        // 后果**算出来给他看**（用户要求：要知道变成什么样，不要套话）。
                        ifApproved = if (file.exists()) describeOverwrite(file, content)
                        else "将在此路径新建文件，写入 ${content.toByteArray().size} 字节；拒绝后不会创建文件。",
                        // 拒绝后的话由界面统一说，这里不再重复一遍套话（原来是 2 行占位文字）
                        ifRejected = "",
                        rememberRule = "allow " + name + " " +
                            com.mobileagent.tools.PermissionRules.suggestPattern(name, path),
                        onRemember = { com.mobileagent.tools.RuleGate.rememberAllow(context, name, path) },
                    )
                    if (!allowed) return ToolResult.error(withRejectNote("用户拒绝写入该文件：$path"))
                }
                if (existedBefore) {
                    // Checkpoint only existing contents, after approval and before write.
                    checkpointBackup = saveCheckpoint(file)
                }
            }

            val result = writeWithDiff(path, content, oldContent, checkpointBackup?.note)
            if (result.ok) {
                // 任务级回滚清单：本轮这个路径改了什么，靠这条记录才能一键还原
                com.mobileagent.checkpoint.RunCheckpointStore.recordFile(
                    context = context,
                    conversationId = RunContextHolder.conversationId,
                    runId = RunContextHolder.runTag,
                    path = path,
                    backupPath = checkpointBackup?.backupPath,
                    existedBefore = existedBefore,
                )
            }
            return result
        }
    }

    // ---------------------------------------------------------------- apply_draft

    /**
     * 把 `spawn_agents(mode=draft)` 产出的草稿**一步**落到目标路径（替代 read_file+write_file 两步）。
     *
     * 安全边界与 write_file 一致：只接受本会话 `subagent-drafts/` 下的草稿；
     * 批量一次审批；逐文件检查点（旧内容备份）+ 回滚清单；受保护路径拒绝。
     */
    inner class ApplyDraftTool : AgentTool {
        override val name = "apply_draft"
        override val description =
            "把子代理暂存的草稿批量写入目标路径。"
        override val parameters = schemaObject(
            properties = mapOf(
                "files" to buildJsonObject {
                    put("type", "array")
                    put(
                        "items",
                        buildJsonObject {
                            put("type", "object")
                            putJsonArray("required") {
                                add(JsonPrimitive("staged_path"))
                                add(JsonPrimitive("target_path"))
                            }
                            put(
                                "properties",
                                buildJsonObject {
                                    put(
                                        "staged_path",
                                        buildJsonObject {
                                            put("type", "string")
                                            put("description", "Absolute staged draft path from the spawn_agents report.")
                                        },
                                    )
                                    put(
                                        "target_path",
                                        buildJsonObject {
                                            put("type", "string")
                                            put("description", "Target absolute path (or ~/… under KAI home).")
                                        },
                                    )
                                    put(
                                        "overwrite",
                                        buildJsonObject {
                                            put("type", "boolean")
                                            put("description", "Allow overwriting an existing target (default false).")
                                        },
                                    )
                                },
                            )
                        },
                    )
                },
            ),
            required = listOf("files"),
        )
        override val risk = ToolRisk.MEDIUM

        override suspend fun execute(args: JsonObject): ToolResult {
            val parsed = com.mobileagent.tools.ApplyDraftSpec.parse(args)
            if (parsed.error != null) return ToolResult.error(parsed.error)
            val draftsRoot = File(
                KaiHome.sessionPath(context, RunContextHolder.conversationId),
                "subagent-drafts",
            )
            // 1) 草稿必须来自本会话的暂存区（防止把任意文件当"草稿"绕过只读边界）
            parsed.entries.forEach { e ->
                if (!com.mobileagent.tools.ApplyDraftSpec.isInsideDraftsRoot(draftsRoot, e.stagedPath) ||
                    !File(e.stagedPath).isFile
                ) {
                    return ToolResult.error(
                        "不是本会话的草稿文件：${e.stagedPath}（只允许应用 $draftsRoot 下的草稿）",
                    )
                }
            }
            // 2) 解析目标路径 + 保护检查 + 覆盖检查
            data class Task(val staged: String, val target: String, val overwrite: Boolean)
            val targets = ArrayList<Task>(parsed.entries.size)
            parsed.entries.forEach { e ->
                val target = resolvePath(e.targetPath)
                if (com.mobileagent.tools.ProtectedPaths.isProtected(context, target)) {
                    return ToolResult.error("受保护文件：$target 不能被 KAI 修改（权限规则/记忆/审计日志）。")
                }
                val file = File(target)
                if (file.isDirectory) return ToolResult.error("$target 是目录，不能当文件写入")
                if (file.exists() && !e.overwrite) {
                    return ToolResult.error(
                        "目标已存在：$target；确认覆盖请传 overwrite=true（覆盖前会做检查点，可回滚）",
                    )
                }
                targets += Task(e.stagedPath, target, e.overwrite)
            }
            // 3) 审批：用户规则拒绝直接失败；ASK 档/自动加载目录（bin/mcp/skills/triggers/memory、工作区指令）需确认一次
            val mode = runCatching { settings.currentApprovalMode() }.getOrDefault(com.mobileagent.tools.ApprovalMode.ASK)
            var needConfirm = false
            targets.forEach { t ->
                val rule = com.mobileagent.tools.RuleGate.check(context, name, t.target)
                if (rule == com.mobileagent.tools.RuleGate.Outcome.Denied) {
                    return ToolResult.error("这条操作被你自己的规则禁止了（$name）：${t.target}")
                }
                val autoLoaded = com.mobileagent.tools.ProtectedPaths.isAutoLoadedPath(context, t.target) ||
                    com.mobileagent.tools.ProtectedPaths.isWorkspaceInstructionPath(
                        WorkspaceHolder.workspace?.let { File(it) },
                        t.target,
                    )
                if (rule != com.mobileagent.tools.RuleGate.Outcome.Allowed &&
                    (mode == com.mobileagent.tools.ApprovalMode.ASK ||
                        (autoLoaded && mode != com.mobileagent.tools.ApprovalMode.YOLO))
                ) {
                    needConfirm = true
                }
            }
            if (needConfirm) {
                val existing = targets.count { File(it.target).exists() }
                val allowed = approval.requestApproval(
                    toolName = name,
                    summary = "应用 ${targets.size} 个草稿文件：\n" +
                        targets.joinToString("\n") { "  ${File(it.staged).name} → ${it.target}" },
                    reason = "把子代理起草的文件写入目标路径（覆盖前会备份旧内容，可回滚）",
                    ifApproved = "将写入 ${targets.size} 个文件" +
                        if (existing > 0) "（其中 $existing 个覆盖旧文件，已备份）" else "",
                    ifRejected = "",
                    rememberRule = "allow $name " +
                        com.mobileagent.tools.PermissionRules.suggestPattern(name, targets.first().target),
                    onRemember = { com.mobileagent.tools.RuleGate.rememberAllow(context, name, targets.first().target) },
                )
                if (!allowed) return ToolResult.error(withRejectNote("用户拒绝应用这些草稿。"))
            }
            // 4) 逐文件落盘：检查点 → 写入（带 diff）→ 回滚清单
            val applied = ArrayList<String>()
            val failed = ArrayList<String>()
            targets.forEach { t ->
                val content = runCatching { File(t.staged).readText() }.getOrNull()
                if (content == null) {
                    failed += "${t.target}（读草稿失败）"
                    return@forEach
                }
                val file = File(t.target)
                runCatching { file.parentFile?.mkdirs() }
                val oldContent = readExistingText(file)
                val existedBefore = file.exists()
                val backup = if (existedBefore) runCatching { saveCheckpoint(file) }.getOrNull() else null
                val result = writeWithDiff(t.target, content, oldContent, backup?.note)
                if (result.ok) {
                    com.mobileagent.checkpoint.RunCheckpointStore.recordFile(
                        context = context,
                        conversationId = RunContextHolder.conversationId,
                        runId = RunContextHolder.runTag,
                        path = t.target,
                        backupPath = backup?.backupPath,
                        existedBefore = existedBefore,
                    )
                    applied += "${t.target}（${content.toByteArray().size} 字节）"
                } else {
                    failed += "${t.target}（${result.output.take(120)}）"
                }
            }
            return when {
                failed.isEmpty() -> ToolResult.ok(
                    "已应用 ${applied.size} 个草稿文件：\n" +
                        applied.joinToString("\n") { "  $it" } + "\n（已记录回滚清单，可回滚）",
                )

                applied.isEmpty() -> ToolResult.error("应用失败：\n" + failed.joinToString("\n"))

                else -> ToolResult.error(
                    "部分应用：成功 ${applied.size} 个，失败 ${failed.size} 个\n成功：" +
                        applied.joinToString("；") + "\n失败：" + failed.joinToString("；"),
                )
            }
        }
    }

    /** 读已有文件的旧文本（限 512KB，diff 用）；不存在/读不了返回 null。 */
    private fun readExistingText(file: File): String? =
        if (file.exists() && file.isFile && file.canRead() && file.length() <= 512 * 1024) {
            runCatching { file.readText() }.getOrNull()
        } else {
            null
        }

    // ---------------------------------------------------------------- edit_file

    inner class EditFileTool : AgentTool {
        override val name = "edit_file"
        override val description =
            "按精确字符串替换修改文件内容。"
        override val parameters = schemaObject(
            properties = mapOf(
                "path" to prop("string"),
                "old_string" to prop("string"),
                "new_string" to prop("string"),
                "replace_all" to prop("boolean"),
            ),
            required = listOf("path", "old_string", "new_string"),
        )
        override val risk = ToolRisk.MEDIUM

        override suspend fun execute(args: JsonObject): ToolResult {
            val rawPath = args.str("path")
            if (rawPath.isNullOrBlank()) return ToolResult.error("缺少 path 参数")
            val path = resolvePath(rawPath)
            if (com.mobileagent.tools.ProtectedPaths.isProtected(context, path)) {
                return ToolResult.error(
                    "受保护文件：$path 不能被 KAI 修改（权限规则/记忆/审计日志）。" +
                        "需要变更请让用户在 App 内或手动操作。",
                )
            }
            val oldString = args.str("old_string")
            if (oldString.isNullOrEmpty()) {
                return ToolResult.error("缺少 old_string 参数（要替换的原文本不能为空；要整文件重写请用 write_file）")
            }
            val newString = args.str("new_string") ?: return ToolResult.error("缺少 new_string 参数")
            val replaceAll = args.bool("replace_all") ?: false

            val file = File(path)
            if (!file.exists()) {
                return ToolResult.error("文件不存在：$path。新建文件请用 write_file。")
            }
            if (!file.isFile) return ToolResult.error("$path 不是文件")
            val oldContent = readExistingText(file)
            if (oldContent == null) {
                PermissionRequestNotice.request(PermissionKind.FILE_ACCESS, "任务需要读取文件原文，但当前没有「所有文件访问」权限。")
                return ToolResult.error(
                    "无法读取 $path 的当前内容（读不到，或文件超过 512KB）。edit_file 需要先能读到原文；" +
                        "超大文件请用 run_shell 处理，或整体改好后 write_file。",
                )
            }

            val plan = EditSupport.plan(oldContent, oldString, newString, replaceAll)
            when (plan) {
                is EditSupport.Plan.NotFound -> return ToolResult.error(
                    "没有找到 old_string（必须与文件内容逐字一致，含缩进与换行）。先 read_file 看当前内容再重试。",
                )

                is EditSupport.Plan.NotUnique -> return ToolResult.error(
                    "old_string 在文件里出现了 ${plan.occurrences} 次，不唯一。多带几行上下文让它唯一，" +
                        "或设 replace_all=true 全部替换。",
                )

                is EditSupport.Plan.Replace -> Unit
            }
            val replaced = plan as EditSupport.Plan.Replace
            val occurrences = replaced.occurrences
            val newContent = replaced.newContent

            // 与 write_file 覆盖同一条审批链：规则表最优先
            val mode = runCatching { settings.currentApprovalMode() }
                .getOrDefault(com.mobileagent.tools.ApprovalMode.ASK)
            val rule = com.mobileagent.tools.RuleGate.check(context, name, path)
            if (rule == com.mobileagent.tools.RuleGate.Outcome.Denied) {
                return ToolResult.error(
                    "这条操作被你自己的规则禁止了（$name）。不要自己改权限规则；" +
                        "确实需要的话请让用户在 App 内修改。",
                )
            }
            // bin/mcp/skills/triggers 是自动加载/执行目录；工作区指令文件会被自动注入 system prompt。
            // 自动审核也要确认（审计 P0-2 / SEC-04 / SEC-05）
            val autoLoaded = com.mobileagent.tools.ProtectedPaths.isAutoLoadedPath(context, path) ||
                com.mobileagent.tools.ProtectedPaths.isWorkspaceInstructionPath(
                    WorkspaceHolder.workspace?.let { java.io.File(it) },
                    path,
                )
            if ((mode == com.mobileagent.tools.ApprovalMode.ASK ||
                    (autoLoaded && mode != com.mobileagent.tools.ApprovalMode.YOLO)) &&
                rule != com.mobileagent.tools.RuleGate.Outcome.Allowed
            ) {
                val allowed = approval.requestApproval(
                    toolName = name,
                    summary = "$path（替换 $occurrences 处）",
                    reason = if (autoLoaded) {
                        "写入 KAI 自动加载/执行目录或工作区指令文件（bin/mcp/skills/triggers、" +
                            "KAI.md/AGENTS.md）：内容会被后续命令或提示词自动使用"
                    } else {
                        "edit_file 修改已存在的文件"
                    },
                    // 后果算出来给他看（与 write_file 同一套量化描述）
                    ifApproved = describeOverwrite(file, newContent),
                    ifRejected = "",
                    rememberRule = "allow " + name + " " +
                        com.mobileagent.tools.PermissionRules.suggestPattern(name, path),
                    onRemember = { com.mobileagent.tools.RuleGate.rememberAllow(context, name, path) },
                )
                if (!allowed) return ToolResult.error(withRejectNote("用户拒绝编辑该文件：$path"))
            }
            val checkpointBackup = saveCheckpoint(file)
            val result = writeWithDiff(
                path = path,
                content = newContent,
                oldContent = oldContent,
                checkpointNote = checkpointBackup.note,
                header = "已编辑 $path（替换 $occurrences 处）",
            )
            if (result.ok) {
                com.mobileagent.checkpoint.RunCheckpointStore.recordFile(
                    context = context,
                    conversationId = RunContextHolder.conversationId,
                    runId = RunContextHolder.runTag,
                    path = path,
                    backupPath = checkpointBackup.backupPath,
                    existedBefore = true,
                )
            }
            return result
        }
    }

    // ---------------------------------------------------------------- list_dir

    inner class ListDirTool : AgentTool {
        override val name = "list_dir"
        override val description =
            "列出目录内容。"
        override val parameters = schemaObject(
            properties = mapOf(
                "path" to prop("string"),
            ),
        )

        override suspend fun execute(args: JsonObject): ToolResult {
            val path = resolvePath(args.str("path"))
            val dir = File(path)
            val direct = if (dir.exists() && dir.isDirectory && dir.canRead()) {
                runCatching { com.mobileagent.util.SafeFiles.listFiles(dir)?.toList() ?: emptyList() }
                    .getOrNull()
            } else {
                null
            }
            if (direct != null) {
                // 2026-11-08 发布前验收修复：外部存储（/sdcard、/storage/...）在未授予
                // 「所有文件访问」时，File API 只返回目录、文件被系统过滤掉（长度 0）；
                // 真机实测"40 个子目录 / 0 个文件 / 0B"，模型因此误以为文件不存在并疯狂试 shell。
                // 只要结果里"有目录却没文件"，就再用 shell/root 列一次，取真实结果。
                val scoped = path.startsWith("/sdcard") || path.startsWith("/storage/")
                val hasDirs = direct.any { it.isDirectory }
                val hasFiles = direct.any { !it.isDirectory }
                if (!scoped || !hasDirs || hasFiles || direct.isEmpty()) {
                    return ToolResult.ok(formatListing(path, direct))
                }
                val viaShell = listViaShell(path)
                if (viaShell.ok) return viaShell
                return ToolResult.ok(
                    formatListing(path, direct) +
                        "\n（提示：当前未授予「所有文件访问」，文件条目可能看不到；root 通道也没取到：" +
                        viaShell.output.take(160) + "）",
                )
            }
            return listViaShell(path)
        }
    }

    private suspend fun listViaShell(path: String): ToolResult {
        if (File(path).exists() && !File(path).isDirectory) {
            return ToolResult.error("$path 不是目录（是文件）。查看内容请用 read_file。")
        }
        // R2-P0-01 二道断言：root 兜底前必须已有审批凭据，否则拒绝（防未来新绕过入口）
        rootReadBlocked("list_dir", path)?.let { return ToolResult.error(it) }
        val result = shell.exec("ls -la ${shq(path)}", asRoot = true, timeoutMs = 20_000)
        return if (result.ok) {
            ToolResult.ok("目录 $path：\n" + result.stdout.trim())
        } else {
            ToolResult.error(
                "无法列出 $path：${result.stderr.trim().ifBlank { "权限不足或路径不存在" }}\n" +
                    "提示：用户可见文件在 /sdcard 下；其他应用私有目录需要 root 或「所有文件访问」权限。",
            )
        }
    }

    /**
     * 审计 R2-P0-01 的**二道断言**：文件工具走 root 兜底读之前，必须已有本会话的审批凭据。
     *
     * 为什么需要：前置判定（`ToolRegistry.SensitiveReadGate`）是纯逻辑；任何未来的新入口或
     * 判定被绕过，都可能在"判定→执行"之间漏网。这里在真正执行 `su -c` 前再判一次：
     * - 目标归一化（`~` 展开、`..` 折叠、`/proc/<pid>/root` 别名、符号链接 canonical）后落在敏感区；
     * - 且没有有效审批凭据 → 直接拒绝，不执行 root 读。
     */
    private fun rootReadBlocked(toolName: String, path: String): String? {
        val sensitive = com.mobileagent.tools.SensitiveReadGate.sensitivePath(
            toolName = toolName,
            rawPath = path,
            workspace = WorkspaceHolder.workspace,
            canonicalize = { p -> runCatching { File(p).canonicalPath }.getOrNull() },
            homeBase = runCatching { KaiHome.base(context).absolutePath }.getOrNull(),
        ) ?: return null
        if (com.mobileagent.tools.SensitiveReadGate.isApproved(sensitive)) return null
        return "安全闸门：$path 需要以 root 读取其它应用/系统数据，但本次调用没有通过审批。" +
            "不要用 shell 或其它工具绕过；确需读取时请重新发起该读取，让用户确认。"
    }

    private fun formatListing(path: String, entries: List<File>): String {
        if (entries.isEmpty()) return "目录 $path 为空"
        val dirs = entries.filter { it.isDirectory }.sortedBy { it.name.lowercase() }
        val files = entries.filter { !it.isDirectory }.sortedBy { it.name.lowercase() }
        val totalBytes = files.sumOf { it.length() }
        return buildString {
            append("目录 $path：${dirs.size} 个子目录，${files.size} 个文件，共 ${humanBytes(totalBytes)}\n")
            dirs.take(200).forEach { append("[目录] ").append(it.name).append('\n') }
            files.take(300).forEach { f ->
                append("[文件] ").append(f.name)
                    .append("  ").append(humanBytes(f.length()))
                    .append('\n')
            }
            if (dirs.size > 200 || files.size > 300) append("…（条目过多已截断）\n")
        }.trimEnd()
    }

    // ---------------------------------------------------------------- search_files

    inner class SearchFilesTool : AgentTool {
        override val name = "search_files"
        override val description =
            "按文件名或内容搜索文件。"
        override val parameters = schemaObject(
            properties = mapOf(
                "path" to prop("string"),
                "name_pattern" to prop("string"),
                "content_pattern" to prop("string"),
                "max_results" to prop("integer"),
            ),
        )

        override suspend fun execute(args: JsonObject): ToolResult {
            val path = resolvePath(args.str("path").takeIf { !it.isNullOrBlank() })
            val namePattern = args.str("name_pattern")?.trim()
            val contentPattern = args.str("content_pattern")?.trim()
            val max = (args.int("max_results") ?: 50).coerceIn(1, 200)

            if (namePattern.isNullOrEmpty() && contentPattern.isNullOrEmpty()) {
                return ToolResult.error("请至少提供 name_pattern（按文件名找）或 content_pattern（按内容找）")
            }

            // 内容搜索：grep -rn 带行号与内容（不再只列文件名）。
            // 输出预算：条数按 max 截断；单条超长会撑爆上下文，所以每条行内容截 200 字符，
            // 整体再以字节上限兜底（head -c）。命中行太多时截断提示模型缩小 pattern。
            val command = if (!contentPattern.isNullOrEmpty()) {
                val bytesCap = max * 300L
                "grep -rnI --exclude-dir=.git -e ${shq(contentPattern)} ${shq(path)} 2>/dev/null " +
                    "| cut -c1-260 | head -n $max | head -c $bytesCap"
            } else {
                val pattern = namePattern ?: return ToolResult.error("请至少提供 name_pattern 或 content_pattern 之一")
                "find ${shq(path)} -maxdepth 6 -iname ${shq(pattern)} 2>/dev/null | head -n $max"
            }
            // R2-P0-01 二道断言：root 兜底前必须已有审批凭据，否则拒绝
            rootReadBlocked("search_files", path)?.let { return ToolResult.error(it) }
            val result = shell.exec(command, asRoot = true, timeoutMs = 60_000)
            val body = result.stdout.trim()
            return when {
                body.isNotEmpty() -> {
                    val hitCount = if (contentPattern.isNullOrEmpty()) -1 else result.stdout.lines().count { it.isNotBlank() }
                    ToolResult.ok(
                        buildString {
                            append("在 $path 下")
                            if (hitCount >= 0) append("命中 $hitCount 行（格式 路径:行号:内容，")
                            else append("找到（最多 $max 条，")
                            if (body.lines().size >= max) append("结果可能更多，请缩小范围）")
                            else append("已全部列出）")
                            append("：\n").append(body)
                        },
                    )
                }

                !result.ok -> ToolResult.error("搜索失败：${result.summary()}")
                else -> ToolResult.ok("在 $path 下没有匹配结果。")
            }
        }
    }

    // ---------------------------------------------------------------- probe_env

    /**
     * 本机开发环境盘点（纯只读，不装任何东西）。
     * 模型在下载/安装/编译前必须先调用；找到 AIDE Pro NDK 就用它的 ndk-build，不要再下一套工具链。
     */
    inner class EnvProbeTool : AgentTool {
        override val name = "probe_env"
        override val description =
            "盘点本机已有的开发工具链。"
        override val parameters = schemaObject()
        override val risk = ToolRisk.LOW

        override suspend fun execute(args: JsonObject): ToolResult {
            val r = shell.exec(EnvProbeScript.probeScript(), asRoot = true, timeoutMs = 60_000)
            val body = r.stdout.trim()
            return if (body.isNotEmpty()) ToolResult.ok(body)
            else ToolResult.error("环境盘点失败：${r.summary()}")
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun shq(value: String): String = shQuote(value)

    private fun humanBytes(bytes: Long): String = when {
        bytes < 1024 -> "${bytes}B"
        bytes < 1024 * 1024 -> "${bytes / 1024}KB"
        bytes < 1024L * 1024 * 1024 -> String.format(java.util.Locale.US, "%.1fMB", bytes / 1024.0 / 1024.0)
        else -> String.format(java.util.Locale.US, "%.2fGB", bytes / 1024.0 / 1024.0 / 1024.0)
    }
}
