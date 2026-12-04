package com.mobileagent.tools.shell

import com.mobileagent.tools.ApprovalMode

/**
 * 命令风险评估：判断 shell 命令是否需要用户确认，并按危险程度分级。
 *
 * 分级（对齐 Codex 的审批思路）：
 * - [RiskLevel.SAFE]：只读 / 常规操作，直接执行；
 * - [RiskLevel.DANGEROUS]：有数据丢失、权限变更或系统设置风险 → 「逐次询问」模式下确认，「自动审核」放行；
 * - [RiskLevel.SEVERE]：格式化、擦除、卸载、重启、远程脚本直执 → 除「完全同意」外都要确认。
 */
object CommandRisk {

    enum class RiskLevel { SAFE, DANGEROUS, SEVERE }

    data class Assessment(
        val level: RiskLevel,
        val reason: String,
        /**
         * 不可逆动作（删用户数据 / 格式化 / 刷机 / 卸载带数据）：
         * 2026-10-30 起「完全同意 YOLO」下**不再确认**（用户明确要求：已开完整权限就别问）；
         * ASK/AUTO 档仍会确认，硬拦截（protected paths / 规则表 deny）不受影响。
         */
        val irreversible: Boolean = false,
        /**
         * AUTO（自动审核）档智能放行（2026-11-18 用户拍板"聪明一点，该拦才拦"）：
         * true = 命令落在**用户空间放行区**（/sdcard、KAI 自家目录）且全文无硬拦标记，
         * DANGEROUS 级也不问——常规开发操作（跑脚本/建目录/复制/清理临时文件）不打扰。
         * SEVERE 永远不置 true；ASK 档不看这个字段（逐次询问照旧）；YOLO 本来就不问。
         * 详见 [autoTierSmartApprove]。
         */
        val autoTierSkip: Boolean = false,
    ) {
        companion object {
            val SAFE = Assessment(RiskLevel.SAFE, "")
        }
    }

    private class Rule(val regex: Regex, val level: RiskLevel, val reason: String)

    private val RULES: List<Rule> = listOf(
        // ---------- 最危险：格式化 / 擦除 / 分区 / 内核 ----------
        Rule(Regex("""\bmkfs(\.\w+)?\b"""), RiskLevel.SEVERE, "格式化文件系统"),
        Rule(Regex("""\bdd\s+[^|]*\bof=["']?/dev"""), RiskLevel.SEVERE, "向分区设备写入数据"),
        Rule(Regex("""\bwipe\b"""), RiskLevel.SEVERE, "擦除数据"),
        Rule(Regex("""\bfastboot\b|\brecovery\b|\bbootloader\b"""), RiskLevel.SEVERE, "刷机/引导操作"),
        Rule(Regex("""\bfdisk\b|\bparted\b|\bformat\b"""), RiskLevel.SEVERE, "分区/格式化"),
        Rule(Regex("""\binsmod\b|\brmmod\b|\bmodprobe\b"""), RiskLevel.SEVERE, "加载/卸载内核模块"),
        Rule(Regex("""\bmount\s+.*(-o\s+rw|remount)\b"""), RiskLevel.SEVERE, "重新挂载分区为可写"),
        Rule(Regex("""\b(curl|wget)\b[^|;&]*\|[^|;&]*\b(sh|bash|su)\b"""), RiskLevel.SEVERE, "从网络下载并直接执行脚本"),
        Rule(Regex("""\bsu\s+-c\s+['"]?\s*(curl|wget)\b[^|;&]*\|"""), RiskLevel.SEVERE, "以 root 执行远程脚本"),
        Rule(Regex("""\brm\s+(-\w*\s+)*-\w*[rf]\w*\s+/(\s|$)"""), RiskLevel.SEVERE, "递归删除根目录"),

        // ---------- 用户的 root / 安全基础设施：一律要确认（真机事故换来的） ----------
        // 事故：用户让它"查一下有没有病毒"，它把面具的相关包 pm disable 了 → root 直接没了、
        // 面具弹出"还原 Magisk 应用"。教训：**root 管理工具、Xposed 框架、安全软件**是用户
        // 自己装的基础设施，动它们不是"清理垃圾"，是拆他的环境 —— 不分级别，一律确认。
        Rule(
            Regex(
                // 关键：包名必须出现在**包管理命令之后的参数位置**才算数。
                // 只匹配"出现过这个词"会误伤 `am start -n com.android.settings/.Settings`
                // ——那只是打开设置页面（测试抓到过）。
                """\b(pm|cmd\s+package)\b[^|;&]*\b(com\.topjohnwu\.magisk|me\.weishu\.kernelsu|""" +
                    """org\.lsposed[\w.]*|de\.robv\.android\.xposed[\w.]*|com\.saurik\.substrate|""" +
                    """eu\.chainfire\.supersu|com\.noshufou\.android\.su|com\.koushikdutta\.superuser)\b""",
            ),
            RiskLevel.SEVERE,
            "对 root 管理工具做包管理操作（会直接破坏用户的 root 环境）",
        ),
        Rule(
            Regex(
                """\bpm\s+(uninstall|disable|hide|suspend|clear)\b[^|;&]*\b(com\.android\.settings|""" +
                    """com\.android\.systemui|com\.google\.android\.gms|com\.android\.vending|""" +
                    """com\.android\.phone|com\.android\.providers\.settings)\b""",
            ),
            RiskLevel.SEVERE,
            "停用/卸载系统核心应用（会让系统功能失效）",
        ),
        // 停用/隐藏/挂起应用：跟"卸载"同级。以前 pm disable 只算 DANGEROUS，
        // 自动审核模式下**不问就执行** —— 面具就是这么被停用掉的。
        Rule(Regex("""\bpm\s+(disable|hide|suspend|enable)\b"""), RiskLevel.SEVERE, "停用/隐藏/挂起应用（可能导致系统或工具失效）"),
        Rule(Regex("""\bcmd\s+package\s+(disable|hide|suspend|set-enabled|enable)\b"""), RiskLevel.SEVERE, "停用/隐藏/挂起应用"),
        // 按**用法**匹配 root/框架工具，而不是"出现过这个词"：
        // grep -r magisk /sdcard 只是查文本，不该拦（拦了就没法用了）；但拿它当操作对象就要拦。
        Rule(
            Regex("""\b(pm|cmd|am)\b[^|;&]*\b(magisk|ksud|kernelsu|lsposed|xposed|shamiko|riru)\b"""),
            RiskLevel.SEVERE,
            "对 root / 框架工具执行包管理操作",
        ),
        Rule(
            Regex("""\b(magisk|ksud|kernelsu|lsposed)\b\s+(--|-[a-z]|module|modules|uninstall|disable|remove|restore)"""),
            RiskLevel.SEVERE,
            "调用 root / 框架工具自身的命令",
        ),
        Rule(Regex("""\brm\b[^|;&]*/data/adb\b"""), RiskLevel.SEVERE, "删除 root 相关目录（/data/adb）"),
        Rule(
            Regex("""\bsetprop\b[^|;&]*(init\.d|selinux|ro\.debuggable|persist\.sys)"""),
            RiskLevel.SEVERE,
            "修改关键系统属性",
        ),

        // ---------- Agent 自身关键文件：权限规则/记忆/审计日志 ----------
        // 文件工具（write_file/edit_file）已经硬拦；root shell 仍可能被用来绕过。
        // 只拦"写"的形态：`cat permissions.txt` 这类只读不拦。
        Rule(
            Regex(
                """(?i)(?:>>?|tee\b|sed\s+-i|rm\b|mv\b|cp\b|chmod\b|chown\b)[^|;&\n]*""" +
                    """(?:files/permissions\.txt|/experience/|/audit/)""",
            ),
            RiskLevel.SEVERE,
            "修改 KAI 自身的权限规则/记忆/审计日志（需要用户明确同意）",
        ),
        // 2026-10 审计 P0-2：files/bin 会进 PATH、files/mcp 会被自动连接、files/skills 会进
        // 提示词——往这些目录写 = 让下一次命令/下一轮对话自动执行它，必须确认。
        Rule(
            Regex(
                """(?i)(?:>>?|tee\b|sed\s+-i|rm\b|mv\b|cp\b|chmod\b|chown\b|truncate\b|install\b|dd\b|python\d*\b|perl\b|node\b|sh\b|bash\b)[^|;&\n]*""" +
                    """(?:files/bin/|files/mcp/|files/skills/)""",
            ),
            RiskLevel.SEVERE,
            "写入 KAI 自动加载/执行目录（bin/mcp/skills），内容会被后续命令或提示词自动使用",
        ),

        // ---------- 危险：删除 / 卸载 / 系统设置 ----------
        Rule(Regex("""\brm\s+(-\w*\s+)*-\w*[rf]\w*"""), RiskLevel.DANGEROUS, "递归/强制删除（rm -r/-f）"),
        Rule(Regex("""\brm\s+(-\w*\s+)*[^-]"""), RiskLevel.DANGEROUS, "删除操作（rm）"),
        Rule(Regex("""\brmdir\b"""), RiskLevel.DANGEROUS, "删除目录"),
        Rule(Regex("""\bshred\b"""), RiskLevel.DANGEROUS, "彻底删除文件"),
        Rule(Regex("""\bpm\s+uninstall\b"""), RiskLevel.SEVERE, "卸载应用"),
        Rule(Regex("""\bpm\s+clear\b"""), RiskLevel.SEVERE, "清除应用数据"),
        Rule(Regex("""\bpm\s+(disable|hide|suspend|enable)\b"""), RiskLevel.SEVERE, "停用/隐藏/挂起应用"),
        Rule(Regex("""\bpm\s+install\b"""), RiskLevel.DANGEROUS, "安装应用"),
        Rule(Regex("""\bcmd\s+package\s+(uninstall|clear)"""), RiskLevel.SEVERE, "卸载/清除应用数据"),
        // 兜底测试发现的漏网写法（原来被判成 SAFE，等于不问就执行）
        Rule(Regex("""\bpm\s+set-user-restriction\b"""), RiskLevel.SEVERE, "修改用户限制（影响应用安装/权限行为）"),
        Rule(Regex("""\bservice\s+call\b"""), RiskLevel.SEVERE, "直接调用系统服务（绕过正常接口，影响不可预期）"),
        Rule(Regex("""\bcmd\s+(appops|device_policy|user|activity)\s+(set|put|remove|start|stop|delete)\b"""), RiskLevel.SEVERE, "通过 cmd 修改系统状态"),
        Rule(Regex("""\bpm\s+(grant|revoke)\b"""), RiskLevel.DANGEROUS, "授予/撤销应用权限"),
        Rule(Regex("""\bsettings\s+delete\b"""), RiskLevel.DANGEROUS, "删除系统设置"),
        Rule(Regex("""\bsettings\s+put\b"""), RiskLevel.DANGEROUS, "修改系统设置"),
        Rule(Regex("""\bdevice_config\s+put\b"""), RiskLevel.DANGEROUS, "修改系统设备配置"),
        Rule(Regex("""\breboot\b|\bshutdown\b|\bpoweroff\b"""), RiskLevel.SEVERE, "重启/关机"),
        Rule(Regex("""\bchmod\s+(-R\s+)?777\b"""), RiskLevel.DANGEROUS, "放开所有权限（chmod 777）"),
        // setuid/setgid 只在**八进制权限的第一位**（chmod 4755 / 2755）或 +s 时出现。
        // 不要写成 [0-7]*[2367]... —— 那会把普通的 644 也判成 setuid（真 bug，测试抓到过）。
        Rule(Regex("""\bchmod\s+(\+s|[0-7]{3,4}[2367])\b"""), RiskLevel.DANGEROUS, "设置特殊权限位（setuid/setgid）"),
        Rule(
            Regex("""\bchmod\s+(-R\s+)?(\+x|[0-7]{3,4})\b[^|;&]*\b(/system|/vendor|/data/adb|/data/system|/data/data)\b"""),
            RiskLevel.SEVERE,
            "改动系统目录权限",
        ),
        Rule(Regex("""\bchown\s+-R\b"""), RiskLevel.DANGEROUS, "递归修改属主"),
        Rule(Regex("""\bsetprop\s+persist\."""), RiskLevel.DANGEROUS, "修改持久系统属性"),

        // ---------- 2026-10 安全审计补充：这些写法以前会被判 SAFE / 需要升级 ----------
        // `setprop` 不只 persist.*：sys.*/debug.* 同样能改系统行为（USB/调试/SELinux 相关）。
        Rule(Regex("""\bsetprop\b"""), RiskLevel.SEVERE, "修改系统属性"),
        Rule(Regex("""\bsvc\s+(power|usb|wifi|data|bluetooth|nfc|location|telephony|network)\b"""), RiskLevel.DANGEROUS, "直接调用系统服务"),
        Rule(Regex("""\bcontent\s+(insert|update|delete|call)\b"""), RiskLevel.DANGEROUS, "直接读写系统内容提供者"),
        Rule(Regex("""\b(am|cmd)\s+(broadcast|startservice|instrument)\b"""), RiskLevel.DANGEROUS, "发送系统广播/启动服务（可触发任意组件）"),
        Rule(Regex("""\bwm\s+(size|density|scaling)\b"""), RiskLevel.DANGEROUS, "修改屏幕分辨率/密度"),
        Rule(Regex("""(?<!\w)(nc|netcat|socat|telnet)\b"""), RiskLevel.DANGEROUS, "网络直连工具（可能用于外传数据）"),
        Rule(Regex("""\biptables\b|\bip\s+(rule|route)\b"""), RiskLevel.SEVERE, "修改网络路由/防火墙规则"),
        Rule(Regex("""\bchmod\s+(\+x|a\+x|u\+x|g\+x|o\+x)\b"""), RiskLevel.DANGEROUS, "给文件加执行权限（可能执行下载来的程序）"),
        Rule(Regex("""\bmonkey\b"""), RiskLevel.DANGEROUS, "随机 UI 操作（可能误触任意界面）"),
        // 停用/隐藏/挂起应用：跟"卸载"同级。以前 pm disable 只算 DANGEROUS，
        // 自动审核模式下**不问就执行** —— 面具就是这么被停用掉的。
        // am force-stop 是 SAFE：停掉一个应用完全可恢复（重开就行），不该为它弹窗
    )

    // ---------------------------------------------------------------------
    // 2026-10 安全审计：把"平凡绕过"堵住（详见审计报告 exec-security.md P0-1）
    // ---------------------------------------------------------------------

    /**
     * 这些可执行文件无法静态证明"只读/无副作用"：解释器、编码器、直接执行器。
     * 命中就至少 DANGEROUS（自动审核会问），避免
     * `sh xxx.sh` / `base64 -d | sh` / `python3 -c ...` 这类绕过。
     */
    private val UNPROVABLE_EXEC = Regex(
        """(?:^|[\s;&|(])(sh|bash|zsh|dash|su|python\d*|perl|ruby|node|php|lua|base64|eval|exec|source|sqlite3|nc|socat|telnet|toybox|busybox)\b""",
    )

    /** find -exec/-execdir：可以执行任意程序（甚至 cp/tee），无法按只读判定。 */
    private val FIND_EXEC = Regex("""\bfind\b[^|;&\n]*\s-(exec|execdir|ok|okdir)\b""")

    /** 直接执行本机路径：`./x`、`/data/local/tmp/x`、`/sdcard/x.sh`。 */
    private val LOCAL_EXEC = Regex("""(?:^|[;&|]\s*)(?:\./|/(?:data|system|sdcard|storage|tmp)/)\S+""")

    /** 受保护的 Agent 自身文件（权限规则/记忆/审计日志）。 */
    private val PROTECTED_MARKERS = listOf(
        "permissions.txt",
        "/experience/",
        "/audit/",
    )

    /**
     * 把命令做一次"去引号/去反斜杠"归一化，专供扫描规则使用。
     *
     * shell 解析后 `r\m` 就是 `rm`、`pm d"isable"` 就是 `pm disable`；
     * 不归一化时黑名单形同虚设（审计已推演绕过：`pm d"isable"`、`r\m -rf`）。
     */
    fun normalizeForScan(command: String): String = command
        .replace("\\", "")
        .replace("'", "")
        .replace("\"", "")
        .replace(Regex("""\s+"""), " ")
        .trim()

    /** shell 层是否在试图写/删受保护文件（写形态，或整条命令无法证明只读）。 */
    fun isProtectedPathWrite(command: String): Boolean {
        val scan = normalizeForScan(command)
        if (PROTECTED_MARKERS.none { scan.contains(it) }) return false
        return !isProvablyReadOnly(scan)
    }

    /** root 读取敏感目录（其它 App 私有数据/系统目录）也应先问一次。 */
    fun touchesSensitiveData(command: String): Boolean {
        val scan = normalizeForScan(command)
        if (scan.contains("com.KAI.ai")) return false
        return listOf(
            "/data/data", "/data/user/", "/data/adb", "/data/system", "/system/", "/vendor/", "/boot/",
        ).any { scan.contains(it) }
    }

    /** 不可逆动作：YOLO 也强制确认（用户拍板：不可逆动作不静默执行）。 */
    private val IRREVERSIBLE = listOf(
        Regex("""\bmkfs(\.\w+)?\b"""),
        Regex("""\bdd\b[^|;&]*\bof=["']?/dev"""),
        Regex("""\bwipe\b"""),
        Regex("""\bfastboot\b"""),
        Regex("""\bshred\b"""),
        Regex("""\brm\s+[^|;&]*/?(?:sdcard|storage|data|mnt|system|vendor)(?:/|\s|$)"""),
        Regex("""\bpm\s+(uninstall|clear)\b"""),
        Regex("""\bcmd\s+package\s+(uninstall|clear)\b"""),
    )

    internal fun isIrreversible(command: String): Boolean {
        val scan = normalizeForScan(command)
        return IRREVERSIBLE.any { it.containsMatchIn(scan) }
    }

    private val CRITICAL_PATHS = listOf(
        "/system", "/vendor", "/data/adb", "/data/data", "/data/system", "/boot", "/dev/block",
    )

    /**
     * 只读命令的白名单：**明确只查不动**的才放行。
     *
     * 为什么需要它：`pm list packages | grep magisk` 会命中"对 root 工具做包管理"的规则，
     * 但它其实只是列清单——「帮我看看装了哪些应用」不该弹确认，否则这功能没法用。
     * 判据是**整条命令里没有任何会改状态的动词**。
     */
    private val READ_ONLY_CALL = Regex(
        // 注意 echo 也在这里：`echo $PATH`、`echo "---"` 是纯只读的诊断动作。
        // 它的危险形态（`echo x > /system/...`）由下面的"真的写文件吗"单独拦，
        // 不要因为 echo 有危险写法就把整个 echo 打成危险 —— 那会天天误拦诊断命令。
        // 2026-11-17 补哈希/探测/路径类（纯只读、无写文件参数）：
        // md5sum/sha*sum/cksum 校验文件、file 探测类型、cut/uniq/tr 纯管道处理——
        // 它们缺席时 `rm 已记住 && ls && md5sum` 这类链的尾段判不了只读，
        // 用户记住了 rm 类却还是被问（真机复现）。sed/awk/sort 故意不加：有 -i/-o 写形态。
        // cd 只改 shell 工作目录无副作用，缺席时每条 `cd X && 只读` 链都被拖累。
        // 2026-11-18 密度测试（E2E 实测唯一残留卡）补 APK 侦察三件套：
        // unzip 只认 -l/-p 读形态（-o/-d 解压写盘不在此列）、od/strings 纯 stdout 转换；
        // awk 仍不加：toybox 无 -i 但载荷里 system()/重定向静态判不了，与 sed 同口径。
        // 同日二修：sed 放开**无 -i/--in-place 的只读过滤形态**（`sed -n 's/x/y/p' f` 是
        // 模型验收链最常用的提取写法，缺席时整条 `n=$(sed -n …)` 判不了只读连弹 5 卡）；
        // `-i`（含 -ni 短参组合/长选项）由负向前瞻排除，写形态照走"真的写文件吗"。
        // 同日三修：wm size/density 无参查询（只读；`wm size set` 写形态由负向前瞻排除）——
        // 模型验收"屏幕分辨率"必用，缺席时整条 $(wm size|sed…) 替换体证明失败。
        // 同日四修（仪器化日志 BLOCKED-BY=subst-body 定位）：awk 进白名单——模型提取列
        // 最爱用 `awk '/x/{print $NF}'`；其写/危险形态由**段级**既有检查兜底
        // （`print > "f"` 命中 WRITES_TO_FILE；`system("rm x")` 命中 MUTATING_CALL）。
        """(?<!\w)(list|show|get|query|dump|path|which|stat|cat|head|tail|less|find|grep|ls|ll|cd|wc|readlink|whoami|df|du|free|uptime|date|echo|printf|md5sum|sha1sum|sha224sum|sha256sum|sha384sum|sha512sum|cksum|file|uname|id|env|printenv|pwd|basename|dirname|realpath|cut|uniq|tr|od|strings|awk)\b|(?<!\w)unzip\s+-[lp]\b|(?<!\w)sed\b(?![^|;&\n]*\s-{1,2}[a-zA-Z-]*i)|(?<!\w)wm\s+(?:size|density)\b(?![^|;&\n]*\bset\b)""",
    )

    /**
     * **真的往文件写**的形态：`> 文件` / `>> 文件`。
     *
     * 关键是把两种东西区分开（真机误拦过）：
     * - `2>&1`、`>&2`：只把错误输出并到标准输出，**不写任何文件** → 不该拦；
     * - `> /system/etc/hosts`：真的写文件 → 必须拦。
     * 原来的写法一见 ">" 就当重定向，于是 `which x 2>&1` 被误判成"可能改动系统数据"。
     * 例外：`2>/dev/null` 里的 /dev/null 是**丢弃设备**，不算写文件（否则读日志这类常见命令会被误拦）。
     *
     * 量词必须用**占有型**（`{1,2}+`、`\s*+`）：普通 `\s*` 会回溯成零宽，
     * 让 `(?!/dev/null)` 前瞻看到的是空格而不是 `/dev/null`——
     * `cat x > /dev/null`（带空格）就被误判成写文件（ReverseRelaxTest 抓到的真 bug）。
     */
    private val WRITES_TO_FILE = Regex("""\d*>{1,2}+\s*+(?!/dev/null)[^&\s|;)]""")

    /** 命令替换的两种写法（用字符码拼，免得源码里再叠一层转义）。 */
    private val SUBSTITUTION_MARKERS = listOf("`", "$(")

    /** 会改动状态的动词：出现在替换体里就要求确认。 */
    private val MUTATING_WORDS = listOf(
        "uninstall", "disable", "rm", "rmdir", "mkdir", "chmod", "chown", "kill",
        "reboot", "wipe", "format", "install", "delete", "remove", "shred", "dd",
    )

    /**
     * 命令替换（反引号或 $()）**里面**藏着会改状态的命令 → 必须确认。
     *
     * 为什么单独一条：替换体运行时才生成，静态证明不了只读（isProvablyReadOnly 会放它走），
     * 但不能就此当它安全 —— `echo `rm -rf /`` 的危险在替换体里，不在外层命令。
     */
    private fun hasDangerousSubstitution(cmd: String): Boolean {
        if (SUBSTITUTION_MARKERS.none { cmd.contains(it) }) return false
        val lowered = cmd.lowercase()
        return MUTATING_WORDS.any { lowered.contains(it) }
    }

    /**
     * 命令里是否有"链式/替换"结构：`;`、`&`、`|`、换行、反引号、`$(`。
     *
     * 为什么需要它（真机漏洞）：`BENIGN_CALL` / `CACHE_CLEANUP` 的语义是"**整条命令**可恢复"，
     * 但旧实现用 `containsMatchIn` 看任意位置——`dumpsys battery; pm disable com.topjohnwu.magisk`
     * 里只要出现 `dumpsys` 就被整条判成 SAFE，审批直接绕过。
     * 现在这类捷径只对单段命令生效；链式命令必须逐段证明只读（[isProvablyReadOnly]）。
     *
     * 引号里的 `;` 是数据不是分隔符，所以先抹掉引号内容再判（与 [isProvablyReadOnly] 同口径）。
     */
    internal fun hasChaining(command: String): Boolean {
        if (command.contains('`') || command.contains("$(")) return true
        val withoutQuotes = QUOTED.replace(command, " ")
        return withoutQuotes.contains(';') ||
            withoutQuotes.contains('&') ||
            withoutQuotes.contains('|') ||
            withoutQuotes.contains('\n') ||
            withoutQuotes.contains('\r')
    }

    /**
     * 用户的 allow 规则能否跳过审批：**只有单段命令可以**。
     *
     * 否则 `allow run_shell pm list *` 会把 `pm list packages; pm disable ...` 一起放行
     * （前缀匹配 + 链式命令，真机审计发现的审批绕过）。链式命令仍走风险分级。
     */
    internal fun allowRuleCanSkipApproval(command: String): Boolean = !hasChaining(command)

    /**
     * 链式命令逐段判定版（2026-11-17 体验修复）：
     * **每一段**都被 [segSafe] 认可（allow 规则覆盖、或可证明只读），整条才放行。
     *
     * 为什么改：模型生成的命令几乎都是链式（`cd 目录 && python3 - <<'EOF'…`），旧实现
     * "链式一律不让规则跳过"导致「以后这类不再问」形同虚设——真机一个任务被连问 4 次，
     * 用户点了"记住"，下一条链式命令照样问。防绕过语义不变：
     * `allow run_shell pm list *` 仍然放不了 `pm list packages; pm disable x`
     * （第二段既不命中规则也不是只读）。
     *
     * @param segSafe 段级判定：true = 该段安全（被规则覆盖或只读）。单段命令直接 true
     *   （调用方已确认规则命中整条）。
     */
    internal fun allowRuleCanSkipApproval(command: String, segSafe: (String) -> Boolean): Boolean {
        if (!hasChaining(command)) return true
        return chainSegments(command).all(segSafe)
    }

    /** heredoc 起始标记（`<<TAG` / `<<-TAG` / 带引号 `<<'TAG'`）。 */
    private val HEREDOC_START = Regex("""<<-?\s*['\"]?([A-Za-z_][A-Za-z0-9_]*)['\"]?""")

    /**
     * 把链式命令切成段（供逐段判定）。**heredoc body 归入其解释器段**，不当独立段：
     * - `cat <<EOF\nrm -rf /\nEOF` 的 body 只是 cat 的 stdin 数据，切出来判反而误伤；
     * - `python3 - <<'EOF'\n…\nEOF` 的 body 属于解释器段——这段放不放行，
     *   由「python3 是否被用户 allow」决定，正是用户点「以后这类不再问」时的心智。
     */
    internal fun chainSegments(command: String): List<String> {
        val lines = command.split('\n')
        val kept = StringBuilder()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val m = HEREDOC_START.find(line)
            if (m != null) {
                val tag = m.groupValues[1]
                kept.append(line).append('\n')
                // 跳过 body：到单独一行的结束标签（或行尾都没有——找不到就吞到底，
                // 宁可整段保守也不把 body 误当独立命令段）。
                var j = i + 1
                while (j < lines.size && lines[j].trim() != tag) j++
                i = j + 1
            } else {
                kept.append(line).append('\n')
                i++
            }
        }
        // heredoc 标记本身（<<'EOF' / <<EOF）是语法不是命令，body 已剔除后标记也没意义，
        // 先整体抹掉（必须在 QUOTED 之前——引号抹除会吞掉 'EOF'，留下裸 `<<` 尾巴）。
        val noMarks = HEREDOC_ANY.replace(kept.toString(), " ")
        // 引号内容是数据不是结构（与 isProvablyReadOnly 同口径），切段前抹掉，
        // 避免 `echo "a;b"` 被引号里的分隔符切开。
        return CHAIN_SPLIT.split(QUOTED.replace(noMarks, " "))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }

    /** 任意位置的 heredoc 起始标记（`<<'EOF'` / `<<EOF` / `<<-TAG`）。 */
    private val HEREDOC_ANY = Regex("""<<-?\s*['\"]?[A-Za-z_][A-Za-z0-9_]*['\"]?""")

    /**
     * 命令（或链中任一段）的解释器头：`cd X && python3 - <<EOF` → `python3`。
     * 没有解释器段返回 null。供 suggestPattern 生成"用户心智里的这一类"。
     */
    fun interpreterHead(command: String): String? =
        chainSegments(command).firstNotNullOfOrNull { seg ->
            SEGMENT_EXEC_HEAD.find(seg.trim())?.groupValues?.get(1)
        }

    /** 段级只读证明（供链式逐段判定的调用方用；口径与 [isProvablyReadOnly] 一致）。 */
    fun segmentProvablyReadOnly(segment: String): Boolean = isProvablyReadOnly(segment)

    /**
     * 命令分隔符：单独出现不能证明"只读"（`ls && rm -rf /`）。
     *
     * ⚠️ `&` 前要排除 `>`（真机 bug）：`which x 2>&1` 里的 `>&` 是**文件描述符复制**，
     * 不是命令串联。原来直接切会把 `2>&1` 切成 `2>&` + `1`，第二段认不出 →
     * 纯诊断命令被判"看不清"要弹窗。
     */
    private val CHAIN_SPLIT = Regex("""\|\||&&|;|\|""")

    /** 带引号的片段（'…' 或 "…"）：里面是**数据**，不该按命令判。 */
    private val QUOTED = Regex("""'[^']*'|"[^"]*"""")

    /**
     * 这条命令是否**逐段都能证明只读**。
     *
     * 为什么要分段（真机误拦过）：`which python3 2>&1; echo "---"; echo $PATH` 整条含有 `;`，
     * 一刀切就会被判"看不清"，于是纯诊断命令也要弹窗。正确做法是**按分隔符切开逐段判**——
     * 每段都是只读命令 → 整条只读；任何一段认不出来或会改状态 → 不放行。
     */
    /**
     * 段首是解释器/执行器时，整段不可能"只读"——`bash -c "ls"` 的 argv[0] 是 bash，
     * 里面的 ls 只是载荷（2026-10 审计：不排掉这个，包装器会把任意代码伪装成只读）。
     */
    private val SEGMENT_EXEC_HEAD = Regex(
        """^\s*(?:\S*/)?(sh|bash|zsh|dash|su|python\d*|perl|ruby|node|php|lua|base64|eval|exec|source|sqlite3|nc|socat|telnet|toybox|busybox)(?:\s|$)""",
    )

    private fun isProvablyReadOnly(cmd: String): Boolean {
        // 子命令替换（反引号或 $() ）：内容运行时才生成，静态证明不了 → 不放行
        if (cmd.contains('`') || cmd.contains("$(")) return false
        // awk/perl/ruby 载荷里的 system("cmd")（2026-11-18 awk 进白名单时抓到的洞）：
        // 载荷在引号里，下面的"剥引号"口径看不到它——必须在**原始文本**上直查；
        // shell 命令行出现 "awk…system(" 组合只可能是解释器载荷调系统，保守拒
        //（grep 搜代码同时含这俩词的边缘误伤可接受：真要看内容用引号外无 awk 的写法）
        if (Regex("""(?<!\w)(awk|perl|ruby)\b""").containsMatchIn(cmd) &&
            Regex("""system\s*\(""").containsMatchIn(cmd)
        ) {
            return false
        }
        // 先把引号里的内容抹掉，避免 `echo "a; rm -rf /"` 里的分号被当成命令分隔
        val withoutQuotes = QUOTED.replace(cmd, " ")
        val segments = CHAIN_SPLIT.split(withoutQuotes).map { it.trim() }.filter { it.isNotEmpty() }
        if (segments.isEmpty()) return false
        for (seg in segments) {
            // 段首是解释器: 里面的"只读命令"是载荷，不是真的只读
            if (SEGMENT_EXEC_HEAD.containsMatchIn(seg)) return false
            // dumpsys：白名单外的只读系统查询（BLOCKED-BY=subst-body 实测：AUTO/开发档
            // 验收链 `b=$(dumpsys battery)` 断在这）。等价改写成 dump 走标准证明；
            // 带 set 子命令（`dumpsys battery set`，写形态）不改写 → 白名单不命中 → 拒。
            val effective =
                if (DUMPSYS_WORD.containsMatchIn(seg) && !Regex("""\bset\b""").containsMatchIn(seg)) {
                    seg.replace(DUMPSYS_WORD, "dump")
                } else {
                    seg
                }
            if (!READ_ONLY_CALL.containsMatchIn(effective)) return false
            if (MUTATING_CALL.containsMatchIn(seg)) return false
            if (WRITES_TO_FILE.containsMatchIn(effective)) return false
        }
        return true
    }

    /** 段内 dumpsys 词（等价改写用；不带 \b 结尾以便 replace 全部出现）。 */
    private val DUMPSYS_WORD = Regex("""(?<!\w)dumpsys\b""")

    /**
     * 会**改状态**的动词。注意这里**故意不含** mv / cp / mkdir / touch：
     * 在手机上挪文件、建目录是日常操作，"看一眼文件夹然后整理一下"不该每次弹窗。
     */
    private val MUTATING_CALL = Regex(
        // `(?<!\w)rm`：不能只写 \brm\b —— 那会匹配到 **am sta[rm]** 里的 "rm"
        // （真 bug：`am start` 被当成删除操作，只读白名单因此失效）
        // chmod / mount / mkfs 故意**不在这里**：chmod 644、chmod +x 是日常操作（给下载的脚本加执行权限），
        // 一刀切会把正常工作拦下来。它们由上面的专门规则按"危险形态"匹配（chmod 777 / setuid / 改系统目录）。
        """(?<!\w)(uninstall|clear|disable|hide|suspend|set-enabled|enable|install|delete|remove|put|rm|rmdir|chown|kill|stop|restart|reboot|wipe|format|flash|remount)\b""",
    )

    /**
     * **明确可恢复**的操作：不弹窗。
     *
     * 判据是"后果能不能一键撤销"：强制停止应用、看电池状态、展开通知栏、清个缓存目录——
     * 这些弹窗只会让用户烦，而且会稀释真正危险那几条的注意力（弹得越多，越没人看）。
     * 测速台实测发现 `am force-stop` 被兜底判成"无法确认影响"——它是可恢复的，不该问。
     */
    private val BENIGN_CALL = listOf(
        Regex("""(?<!\w)am\s+force-stop\b"""),          // 停掉应用：重开就行
        Regex("""(?<!\w)cmd\s+statusbar\b"""),           // 展开/收起通知栏
        Regex("""(?<!\w)input\s+(tap|swipe|keyevent|text)\b"""), // 界面操作，看得见
        Regex("""(?<!\w)dumpsys\b"""),                    // 只读
        Regex("""(?<!\w)logcat\b[^|;&]*(-d|--dump)\b"""), // 读取日志
    )

    /** 清缓存/临时目录：会删东西，但删的是可再生的垃圾。 */
    private val CACHE_CLEANUP = Regex(
        """(?<!\w)rm\s+(-\w+\s+)*[^|;&]*/(cache|Cache|\.cache|tmp|\.tmp|temp)(/|\s|$)""",
    )

    // ---------------------------------------------------------------------
    // 审计 P0-4 / P0-9：解析"写入目标"，落在 Agent 自动加载/执行目录 → SEVERE
    //
    // 旧实现只按文本匹配"动词白名单 + files/bin/（带尾斜杠）"，等价推演中被
    // `cp payload .`（workdir=files/bin）、`tar -C …/files/bin`、`ln -sf …`、
    // `cp … /…/files/bin`（无尾斜杠）全部绕过（审计 P0-9）。这里改为**解析目标路径**，
    // 再判断目标是否落在自动加载/执行目录。
    // ---------------------------------------------------------------------

    /** 会被 Agent 自动加载/执行的目录标记：绝对路径片段（guest 里 App 私有目录映射成 /kai）。 */
    private val AUTO_LOADED_TARGET_MARKERS = listOf(
        "/files/bin", "/files/mcp", "/files/skills", "/files/triggers", "/files/memory",
        "/kai/bin", "/kai/mcp", "/kai/skills", "/kai/triggers", "/kai/memory",
    )

    /**
     * 有"写目标"语义的命令（cp/mv/ln/install 的最后一个参数、tar -C/-f、unzip -d、tee 文件、
     * curl/wget 的输出、dd 的 of=、git clone 的目标目录）。
     */
    private val WRITE_VERBS = setOf(
        "cp", "mv", "ln", "install", "rsync", "tar", "unzip", "tee",
        // R2-P1（SEC-02 补闸）：审计报告里的 SAFE 样本逐个纳入
        "curl", "wget", "dd", "git",
    )

    /**
     * 解析命令里所有**写入目标**（纯逻辑，审计 P0-4/P0-9）：
     * - 重定向 `> file` / `>> file`（排除 `/dev/null` 与 `2>&1` 这类 fd 操作）；
     * - `cp/mv/ln/install/rsync` 的最后一个位置参数（`ln` 另取链接名）、`-t DIR`；
     * - `tar -C DIR` / `--directory=DIR` / `-f ARCHIVE`；
     * - `unzip -d DIR`；`tee FILE...`。
     *
     * 相对目标按 [workdir] 拼成绝对路径（以前 workdir 完全不参与风险判定，是审计 P0-9 的绕过面）。
     * 解析不出来（workdir 为空且目标是相对路径）就跳过，绝不凭空判定。
     */
    fun targetPaths(command: String, workdir: String? = null): List<String> {
        val targets = ArrayList<String>()
        // ① 重定向目标（`2>/dev/null`、`>&2` 不含"字符 + > + 目标"的形态，天然不命中）
        Regex("""(?:^|[^0-9&>])>>?\s*([^\s;&|]+)""").findAll(command).forEach { m ->
            val t = m.groupValues[1].trim().trim('\'', '"')
            if (t.isNotEmpty() && t != "/dev/null") targets.add(t)
        }
        // ② 写命令的参数
        shellSegments(command).forEach { tokens ->
            val verbIndex = tokens.indexOfFirst { it.substringAfterLast('/') in WRITE_VERBS }
            if (verbIndex < 0) return@forEach
            val verb = tokens[verbIndex].substringAfterLast('/')
            // 含 ">" 的 token 是重定向（已单独处理），不参与位置参数判断
            val args = tokens.drop(verbIndex + 1).filter { it.isNotEmpty() && !it.contains('>') }
            when (verb) {
                "tar" -> {
                    var hasDirTarget = false
                    args.forEachIndexed { i, arg ->
                        when {
                            arg == "-C" || arg == "--directory" -> args.getOrNull(i + 1)?.let {
                                targets.add(it)
                                hasDirTarget = true
                            }
                            arg.startsWith("--directory=") -> {
                                targets.add(arg.removePrefix("--directory="))
                                hasDirTarget = true
                            }
                            arg.startsWith("--file=") -> targets.add(arg.removePrefix("--file="))
                            arg == "-f" -> args.getOrNull(i + 1)?.let { targets.add(it) }
                            // 短选项簇里的 f（-czf out.tgz / -cfout.tar）：f 后面还有字符就是同 token 的文件名
                            arg.startsWith("-") && !arg.startsWith("--") -> {
                                val cluster = arg.substring(1)
                                val fIndex = cluster.indexOf('f')
                                if (fIndex >= 0) {
                                    val tail = cluster.substring(fIndex + 1)
                                    if (tail.isNotEmpty()) targets.add(tail)
                                    else args.getOrNull(i + 1)?.let { targets.add(it) }
                                }
                            }
                        }
                    }
                    // R2-P1：没有 -C 时 tar 默认解到 **CWD**（= workdir）；把 "." 当目标才能被判定。
                    if (!hasDirTarget) targets.add(".")
                }

                "unzip" -> {
                    val d = args.indexOfFirst { it == "-d" }
                    if (d >= 0) {
                        args.getOrNull(d + 1)?.let { targets.add(it) }
                    } else {
                        // R2-P1：没有 -d 时默认解到 CWD（= workdir）
                        targets.add(".")
                    }
                }

                "tee" -> args.filterNot { it.startsWith("-") }.forEach { targets.add(it) }

                // R2-P1：curl 的 -o/--output 指定文件，-O 落到 CWD；无输出参数时只打印到 stdout
                "curl" -> {
                    var wrote = false
                    args.forEachIndexed { i, arg ->
                        when {
                            arg == "-o" || arg == "--output" -> {
                                args.getOrNull(i + 1)?.let { targets.add(it); wrote = true }
                            }
                            arg.startsWith("--output=") -> {
                                targets.add(arg.removePrefix("--output="))
                                wrote = true
                            }
                            arg == "-O" || arg == "--remote-name" -> {
                                targets.add(".")
                                wrote = true
                            }
                        }
                    }
                    if (!wrote) Unit
                }

                // R2-P1：wget 默认把内容写到 CWD 的文件；-O 指定文件（"-" 表示 stdout 不写盘）
                "wget" -> {
                    var wrote = false
                    args.forEachIndexed { i, arg ->
                        when {
                            arg == "-O" || arg == "--output-document" -> {
                                val out = args.getOrNull(i + 1)
                                if (!out.isNullOrBlank() && out != "-") {
                                    targets.add(out)
                                    wrote = true
                                }
                            }
                            arg.startsWith("--output-document=") -> {
                                val out = arg.removePrefix("--output-document=")
                                if (out.isNotBlank() && out != "-") {
                                    targets.add(out)
                                    wrote = true
                                }
                            }
                            arg.startsWith("-") && !arg.startsWith("--") -> {
                                // 短选项簇里的 O（-qO file / -qO-）
                                val cluster = arg.substring(1)
                                val oIndex = cluster.indexOf('O')
                                if (oIndex >= 0) {
                                    val tail = cluster.substring(oIndex + 1)
                                    val out = if (tail.isNotEmpty()) tail else args.getOrNull(i + 1)
                                    if (!out.isNullOrBlank() && out != "-") {
                                        targets.add(out)
                                        wrote = true
                                    }
                                }
                            }
                        }
                    }
                    if (!wrote) targets.add(".")
                }

                // R2-P1：dd 的输出目标只在 of= 里
                "dd" -> args.filter { it.startsWith("of=") }.forEach {
                    targets.add(it.removePrefix("of=").trim('\'', '"'))
                }

                // R2-P1：git clone 的目标目录（第二个位置参数；缺省 = CWD）
                "git" -> {
                    if (args.firstOrNull() == "clone") {
                        val positional = args.drop(1).filterNot { it.startsWith("-") }
                        targets.add(positional.getOrNull(1) ?: ".")
                    }
                }

                else -> {
                    // R2-P1：长选项形式 --target-directory=DIR（旧实现只认 -t，可绕过）
                    val longTargetDir = args.firstOrNull { it.startsWith("--target-directory=") }
                    if (longTargetDir != null) {
                        targets.add(longTargetDir.removePrefix("--target-directory="))
                    } else {
                        val tIndex = args.indexOfFirst { it == "-t" }
                        if (tIndex >= 0) {
                            args.getOrNull(tIndex + 1)?.let { targets.add(it) }
                        } else {
                            // 位置参数（跳过选项）：cp/mv/install 的目标是最后一个，ln 的是链接名
                            val positional = args.filterNot { it.startsWith("-") }
                            positional.lastOrNull()?.let { targets.add(it) }
                            if (verb == "ln") positional.getOrNull(1)?.let { targets.add(it) }
                        }
                    }
                }
            }
        }
        return targets.mapNotNull { canonicalTarget(it, workdir) }.distinct()
    }

    /** 命令是否在往 Agent **自动加载/执行目录**（files/bin|mcp|skills|triggers，guest 下 /kai/…）写东西。 */
    fun writesToAutoLoadedPath(command: String, workdir: String? = null): Boolean =
        targetPaths(command, workdir).any { isAutoLoadedTarget(it) }

    private fun isAutoLoadedTarget(path: String): Boolean {
        val p = path.trimEnd('/')
        return AUTO_LOADED_TARGET_MARKERS.any { marker ->
            p == marker || p.endsWith(marker) || p.contains("$marker/")
        }
    }

    /**
     * shell 展开：`$VAR`、`${…}`、`$(…)`、反引号 —— 静态解析看不到真实落点。
     *
     * 注意（真机 2026-10-25）：Android 的 ICU 正则比 JVM 严格，未转义的 `}` 会直接抛
     * PatternSyntaxException → CommandRisk 类初始化失败 → run_shell 全部报
     * ExceptionInInitializerError。这里必须转义 `\}`，并在真机正则兼容探针里跑过。
     */
    private val SHELL_EXPANSION = Regex("""(\$[A-Za-z_{(]|\$\{[^}]*\}|`)""")

    /** 带"写目标"语义、且目标可能被 shell 展开隐藏的命令（复审 P1-6）。 */
    private val UNRESOLVED_WRITE_VERBS = WRITE_VERBS + setOf("sed", "perl", "truncate")

    /**
     * 写动词的目标里是否出现 shell 展开（复审 P1-6）。
     *
     * `F=/data/user/0/com.KAI.ai/files; cp payload $F/bin/kai` 这类命令：
     * [targetPaths] 看到的目标是 `$F/bin/kai`（拼到 workdir 后不含任何自动加载目录标记），
     * 旧规则（文本里必须有 `files/bin/`）也不命中 → 被判 SAFE 静默执行。
     * 这里把"写动词 + 无法静态解析的目标"统一降到 DANGEROUS（ASK/AUTO 都会问）。
     *
     * 覆盖：重定向到 `$X`、cp/mv/ln/install/rsync/tee/tar/unzip/curl -o/wget -O/dd of=、
     * `sed -i`、`perl -i`、`truncate`。纯字面量命令不受影响（仍走原解析/规则表）。
     */
    internal fun hasUnresolvedWriteTarget(command: String): Boolean {
        // ① 重定向到变量目标：`echo x > "$F"` / `cmd >> $D/log`
        Regex("""(?:^|[^0-9&>])>>?\s*([^\s;&|]+)""").findAll(command).forEach { m ->
            val t = m.groupValues[1].trim().trim('\'', '"')
            if (t.isNotEmpty() && t != "/dev/null" && SHELL_EXPANSION.containsMatchIn(t)) return true
        }
        // ② 只检查"写动词真正的目标参数"（不是任意参数）：否则 `curl -o out "$URL"` 这类
        // URL 里带变量会被误判（NOISE）。各动词的目标位置见 targetPaths 的解析规则。
        shellSegments(command).forEach { tokens ->
            val verbIndex = tokens.indexOfFirst { it.substringAfterLast('/') in UNRESOLVED_WRITE_VERBS }
            if (verbIndex < 0) return@forEach
            val verb = tokens[verbIndex].substringAfterLast('/')
            // 复审 P1-6：命令替换/反引号会把真实目标藏起来（`cp payload $(echo /tmp)/x`），
            // 静态解析看不到落点 → 该类写命令至少 DANGEROUS（ASK/AUTO 都会问）。
            if (tokens.any { it.contains("$(") || it.contains('`') }) return true
            val args = tokens.drop(verbIndex + 1).filter { it.isNotEmpty() && !it.contains('>') }
            fun after(flag: String): String? {
                val i = args.indexOf(flag)
                return if (i >= 0) args.getOrNull(i + 1) else null
            }
            fun hasExpansion(value: String?): Boolean =
                !value.isNullOrBlank() && SHELL_EXPANSION.containsMatchIn(value)
            val hit = when (verb) {
                "curl" -> hasExpansion(after("-o")) || hasExpansion(after("--output")) ||
                    hasExpansion(args.firstOrNull { it.startsWith("--output=") }?.removePrefix("--output="))
                "wget" -> hasExpansion(after("-O")) || hasExpansion(after("--output-document")) ||
                    hasExpansion(args.firstOrNull { it.startsWith("--output-document=") }?.removePrefix("--output-document="))
                "dd" -> hasExpansion(args.firstOrNull { it.startsWith("of=") }?.removePrefix("of="))
                "git" -> {
                    if (args.firstOrNull() == "clone") {
                        hasExpansion(args.drop(1).filterNot { it.startsWith("-") }.getOrNull(1))
                    } else false
                }
                "tar" -> {
                    // -C DIR / --directory=DIR / -f ARCHIVE（含 -czf ARCHIVE 这类短选项簇）
                    val clusterFile = args.mapIndexedNotNull { i, a ->
                        if (a.length > 1 && a.startsWith("-") && !a.startsWith("--")) {
                            val fIndex = a.substring(1).indexOf('f')
                            if (fIndex >= 0) {
                                val tail = a.substring(1).substring(fIndex + 1)
                                if (tail.isNotEmpty()) tail else args.getOrNull(i + 1)
                            } else null
                        } else null
                    }.firstOrNull()
                    hasExpansion(after("-C")) || hasExpansion(after("--directory")) ||
                        hasExpansion(args.firstOrNull { it.startsWith("--directory=") }?.removePrefix("--directory=")) ||
                        hasExpansion(clusterFile)
                }
                "unzip" -> hasExpansion(after("-d"))
                "sed" -> if (args.none { it == "-i" || it.startsWith("-i") }) false
                    else hasExpansion(args.filterNot { it.startsWith("-") }.lastOrNull())
                "perl" -> if (args.none { it.startsWith("-") && it.contains('i') }) false
                    else hasExpansion(args.filterNot { it.startsWith("-") }.lastOrNull())
                else -> hasExpansion(args.filterNot { it.startsWith("-") }.lastOrNull())
            }
            if (hit) return true
        }
        return false
    }

    private fun canonicalTarget(target: String, workdir: String?): String? {
        val raw = target.trim().trim('"', '\'').replace('\\', '/')
        if (raw.isEmpty()) return null
        val absolute = if (raw.startsWith("/")) {
            raw
        } else {
            val base = workdir?.trim()?.replace('\\', '/')?.trimEnd('/') ?: return null
            "$base/$raw"
        }
        return ShellTools.normalizeRootPath(absolute)
    }

    /** 把命令切成若干"段"（`;`/`&`/`|`/换行分隔），每段是去掉引号的 token 列表。 */
    private fun shellSegments(command: String): List<List<String>> {
        val segments = ArrayList<List<String>>()
        var current = ArrayList<String>()
        val token = StringBuilder()
        var quote: Char? = null
        fun flushToken() {
            if (token.isNotEmpty()) {
                current.add(token.toString())
                token.clear()
            }
        }

        fun flushSegment() {
            flushToken()
            if (current.isNotEmpty()) {
                segments.add(current)
                current = ArrayList()
            }
        }

        command.forEach { c ->
            when {
                quote != null -> if (c == quote) quote = null else token.append(c)
                c == '\'' || c == '"' -> quote = c
                c == ';' || c == '|' || c == '&' || c == '\n' -> flushSegment()
                c.isWhitespace() -> flushToken()
                else -> token.append(c)
            }
        }
        flushSegment()
        return segments
    }

    /**
     * 对外暴露的"静态可证明只读"判定（2026-11-02 计划模式门禁用）。
     *
     * 语义与内部 [isProvablyReadOnly] 完全一致：链式命令每段都是只读才算只读；
     * 解释器包装（bash -c / python -c 等）、子命令替换、无法识别的段一律不算。
     * 计划模式下只有返回 true 的 run_shell 才允许执行。
     */
    fun isReadOnlyCommand(command: String): Boolean = isProvablyReadOnly(command.trim())

    fun assess(command: String, workdir: String? = null): Assessment {
        // 2026-11-18 AUTO 档智能化：等级判定不动（UI 展示语义保留），DANGEROUS 级
        // 若通过"作用范围 + 可恢复性"智能判定 → 标记 autoTierSkip，AUTO 档不问。
        // SEVERE 永不跳过；hasChaining 的逐段安全已由 autoTierSmartApprove 内部处理。
        val raw = assessInternal(command, workdir)
        if (raw.level == RiskLevel.DANGEROUS && autoTierSmartApprove(command, workdir)) {
            return raw.copy(autoTierSkip = true)
        }
        return raw
    }

    private fun assessInternal(command: String, workdir: String? = null): Assessment {
        val cmd = command.trim()
        if (cmd.isEmpty()) return Assessment.SAFE
        // 归一化后的文本专供规则扫描：去掉引号/反斜杠，堵 `pm d"isable"`、`r\m` 这类拆词绕过。
        // 链式判定仍用原文（引号里的 ; 是数据，不能当分隔符）。
        val scan = normalizeForScan(cmd)
        val irreversible = isIrreversible(scan)

        // 审计 P0-4/P0-9：先解析真实写入目标，落在 Agent 自动加载/执行目录 → SEVERE。
        // 必须放在"可恢复操作直接放行"之前：`dumpsys > …/files/bin/frida/frida-server`
        // 这类命令的动词是只读的，但目标会进 PATH，不能按只读放过。
        if (writesToAutoLoadedPath(cmd, workdir)) {
            return Assessment(
                RiskLevel.SEVERE,
                "写入 KAI 自动加载/执行目录（bin/mcp/skills/triggers/memory），内容会被后续命令或提示词自动使用",
                irreversible = false,
            )
        }

        // R2-P1: workdir 直接落在自动加载/执行目录 → 任何相对写入都可能被自动执行（SEVERE）
        // 这条把"相对目标解析"整类收口：tar 默认解到 CWD、curl -O、git clone、wget 默认落盘、
        // 命令替换里的相对写……即使 targetPaths 认不出动词，只要工作目录在自动加载目录里就必须问。
        val normalizedWorkdir = ShellTools.normalizeRootPath(workdir)
        if (normalizedWorkdir != null && isAutoLoadedTarget(normalizedWorkdir)) {
            return Assessment(
                RiskLevel.SEVERE,
                "工作目录在 KAI 自动加载/执行目录（bin/mcp/skills/triggers/memory）里，写入会被后续命令自动执行",
                irreversible = false,
            )
        }

        // R2-P1（SEC-02 补闸）：命令替换（`…` / $(…)）里出现自动加载目录标记时，目标无法静态
        // 解析但落点已写在文本里 → 直接 SEVERE（配合上面的 workdir 直判覆盖相对目标）。
        if ((cmd.contains("$(") || cmd.contains('`')) &&
            AUTO_LOADED_TARGET_MARKERS.any { scan.contains(it) }
        ) {
            return Assessment(
                RiskLevel.SEVERE,
                "命令替换里写入 KAI 自动加载/执行目录（bin/mcp/skills/triggers/memory）",
                irreversible,
            )
        }

        // P1-6（2026-10 复审）：写动词的目标里带 shell 展开（$VAR / ${…} / $(…) / 反引号）→
        // 静态解析看不到真实落点，`F=/data/.../files; cp payload $F/bin/x` 这类可以绕过上面的
        // marker 判定。至少 DANGEROUS（ASK/AUTO 都要问，YOLO 按不可逆语义走）。
        if (hasUnresolvedWriteTarget(cmd)) {
            return Assessment(
                RiskLevel.DANGEROUS,
                "写入目标包含变量/命令替换，无法静态确认落点（可能写进 KAI 自动加载/执行目录）",
                irreversible,
            )
        }

        // 明确可恢复的操作：不问（否则弹窗太多，真正危险的反而没人看）。
        // **只对单段命令生效**：`dumpsys battery; pm disable ...` 不能整条套用"可恢复"结论，
        // 否则链在后面的危险命令会跟着被免审批（真机审计发现的 P0）。
        if (!hasChaining(cmd) &&
            (BENIGN_CALL.any { it.containsMatchIn(scan) } || CACHE_CLEANUP.containsMatchIn(scan))
        ) {
            return Assessment.SAFE
        }

        // Agent 自身的权限规则/记忆/审计日志：shell 层直接按 SEVERE 处理（写入会用脚本再硬拦一次）。
        if (isProtectedPathWrite(cmd)) {
            return Assessment(
                RiskLevel.SEVERE,
                "修改 KAI 自身的权限规则/记忆/审计日志（需要用户明确同意）",
                irreversible = false,
            )
        }

        // 命令替换里藏着会改状态的命令 → 必须确认（静态分不清它的输出，不能当安全）
        if (hasDangerousSubstitution(cmd)) {
            return Assessment(RiskLevel.SEVERE, "命令替换里包含会改动系统或数据的命令", irreversible)
        }

        // find -exec / ./x / /data/local/tmp/x：能执行任意程序，不能按只读判。
        // 必须放在"逐段证明只读"之前 —— find -exec cp 的 argv 里只有 find 这个词，
        // 会被 isProvablyReadOnly 误判成只读（审计复现）。
        if (FIND_EXEC.containsMatchIn(scan)) {
            return Assessment(RiskLevel.DANGEROUS, "find -exec 可以执行任意程序，无法确认影响", irreversible)
        }
        if (LOCAL_EXEC.containsMatchIn(scan)) {
            return Assessment(RiskLevel.DANGEROUS, "直接执行本机文件（可能是刚下载的程序）", irreversible)
        }

        // 逐段证明只读 → 直接放行。避免"看一眼装了什么应用""echo $PATH"这类诊断都要弹窗。
        // 判据在 isProvablyReadOnly 里：分段、每段都只读、且不真写文件。
        if (isProvablyReadOnly(scan)) return Assessment.SAFE

        for (rule in RULES) {
            if (rule.regex.containsMatchIn(scan)) {
                val critical = CRITICAL_PATHS.firstOrNull { scan.contains(it) }
                val reason = if (critical != null) "${rule.reason}（涉及 $critical）" else rule.reason
                // 危险等级规则 + 命中系统关键路径 → 升到 SEVERE（审计：cp/tee 到 /system 以前是 SAFE）
                val level = if (critical != null && rule.level == RiskLevel.DANGEROUS) {
                    RiskLevel.SEVERE
                } else {
                    rule.level
                }
                return Assessment(level, reason, irreversible)
            }
        }

        // 未命中规则、但确实指向系统/其它 App 数据 → 至少 SEVERE（写系统分区/私有数据）。
        val critical = CRITICAL_PATHS.firstOrNull { scan.contains(it) }
        if (critical != null) {
            return Assessment(
                RiskLevel.SEVERE,
                "命令涉及系统关键路径 $critical，但无法证明是只读操作",
                irreversible,
            )
        }
        if (Regex(""">\s*/(system|vendor|boot|dev/block)""").containsMatchIn(scan)) {
            return Assessment(RiskLevel.SEVERE, "向系统分区写入数据", irreversible)
        }

        // 解释器/编码器/直连工具：能跑任意代码或外传数据，至少问一次。
        if (UNPROVABLE_EXEC.containsMatchIn(scan)) {
            return Assessment(
                RiskLevel.DANGEROUS,
                "使用了无法静态确认安全的可执行文件（解释器/编码器/直连工具）",
                irreversible,
            )
        }

        // 兜底：认不出来的命令**不等于安全**。
        // 只要它看起来会改状态（有写/删/装/停/改这类动词，或带重定向），就归 DANGEROUS → 问用户。
        // 宁可多问一句，也不要因为"规则表没想到"而替他放行（面具那次就是规则表没想到）。
        // 用 WRITES_TO_FILE 而不是裸的 `cmd.contains(">")`（真机 bug）：
        // `2>&1`、`2>/dev/null` 这些**文件描述符操作**都含 ">"，但一个字节都不写文件；
        // 原来那句会让所有带 > 的命令（包括纯诊断）都被判"看不清"要弹窗。
        if (MUTATING_CALL.containsMatchIn(scan) || WRITES_TO_FILE.containsMatchIn(scan)) {
            return Assessment(
                RiskLevel.DANGEROUS,
                "无法确认这条命令的影响（可能改动系统或数据），需要你确认",
                irreversible,
            )
        }
        return Assessment.SAFE
    }

    /**
     * 结合当前权限模式判断是否需要弹确认。
     *
     * **自动审核的判据是"能不能证明它安全"，不是"它是不是最危险的那一档"**。
     * 以前这里是 `level == SEVERE` —— 结果是只要规则表没抓到、或只判到 DANGEROUS，
     * 就**不问直接执行**。真机事故就是这么来的：`pm disable com.topjohnwu.magisk`
     * 当时只算 DANGEROUS，于是面具被停用、root 没了。
     *
     * 现在的语义：
     * - SAFE（**已证明**只读/无副作用）→ 直接执行；
     * - DANGEROUS / SEVERE（可能删数据、改状态、动 root 环境）→ 问用户；
     * - 规则表没抓到的陌生命令 → 只要能改状态就落到 DANGEROUS（见 [assess] 的保守兜底），照样会问。
     *
     * 换句话说：**机器判断只是地板，不是天花板** —— 判不准的时候宁可问一句。
     */
    fun needsApproval(assessment: Assessment, mode: ApprovalMode): Boolean = when (mode) {
        ApprovalMode.ASK -> assessment.level != RiskLevel.SAFE
        // 2026-11-18 AUTO 档智能化（用户拍板）：DANGEROUS 级若通过"用户空间放行区 +
        // 可恢复性"判定（autoTierSkip）→ 不问。体验实测：修复前一个网页任务被 4 连问，
        // 全是"解释器/写文件/清理临时文件"这类常规开发操作。
        ApprovalMode.AUTO -> assessment.level != RiskLevel.SAFE && !assessment.autoTierSkip
        // 2026-10-30 用户明确推翻旧规则（原：YOLO 也不静默执行不可逆动作）：
        // "我已经开启完整权限，删除文件这类不要再问我" → YOLO 下一律不弹审批。
        // 仍然生效的是**硬拦截**（不是"问"）：permissions.txt 的 deny、ProtectedPaths 禁写、
        // 通知触发的任务（外部通知不能驱动零审批副作用，见 ToolRegistry.riskGate）。
        ApprovalMode.YOLO -> false
    }

    // ---------------------------------------------------------------------
    // 2026-11-18 AUTO 档智能放行：按「作用范围 + 可恢复性」，不按命令形态。
    //
    // 用户原话："优化一下，让它聪明一点，什么时候该拦，什么时候不该拦。"
    // 实测痛点：模型生成的命令几乎都是链式/解释器形态（cd 目录 && python3 - <<EOF），
    // 全被"解释器/写文件"规则打成 DANGEROUS → 一个网页任务 4 连问，全是常规开发操作。
    //
    // 判定原则：
    // - 放：目标全在**用户空间**（/sdcard 公共区、KAI 自家 files/），操作可重来
    //   （建目录/复制/跑脚本/清理临时文件）——出错重跑就行，不值得打断；
    // - 拦：SEVERE 动词（全文扫，含解释器载荷——python -c 里的 reboot 也拦）、系统区域、
    //   他人 App 私有数据、网络外传工具、root 提权、浅层整体删除（rm -rf /sdcard/Download）。
    // ---------------------------------------------------------------------

    /** 全文出现即拦（含解释器载荷）：SEVERE 级动词。 */
    private val AUTO_HARD_BLOCK = Regex(
        """\b(mkfs(\.\w+)?|wipe|fastboot|fdisk|parted|flash_image|insmod|rmmod|modprobe|""" +
            """reboot|shutdown|poweroff|uninstall|setprop|svc\s+(power|usb|wifi|data)\b|""" +
            """pm\s+(uninstall|clear|disable|hide|suspend|install|grant|revoke)|""" +
            """cmd\s+package|settings\s+(put|delete)|iptables|service\s+call)\b""",
    )

    /** 系统区域：出现在命令里就问（不分读写——读系统配置也可能是取证敏感操作，保守）。 */
    private val AUTO_SYSTEM_AREAS = listOf(
        "/system", "/vendor", "/data/adb", "/data/system", "/data/misc",
        "/proc", "/sys", "/dev/block", "/data/local/tmp",
    )

    /** 他人 App 私有数据（KAI 自家目录除外）。 */
    private val AUTO_OTHERS_PRIVATE = Regex("""/data/data/(?!com\.KAI\.ai[/\s"'])""")

    /** 网络外传工具：能直接建连接把数据送出去。 */
    private val AUTO_EXFIL_TOOLS = Regex("""(?<!\w)(nc|netcat|socat|telnet)\b""")

    /** root 提权/包装器：AUTO 档不放（提权后判定全部失效）。 */
    private val AUTO_PRIV_ESC = Regex("""(?<!\w)(su|toybox|busybox)\b""")

    /** 命令里的绝对路径 token（归一化后的扫描文本）。 */
    // 真实路径不含正则元字符——awk 载荷里的 /^battery_level=/ 之类会被当成绝对路径
    // 误扫（BLOCKED-BY=path-token 实测），过滤掉这类"正则样 token"。
    private val AUTO_PATH_TOKEN = Regex("""(?:^|[\s;&|(=:])(/[^\s;&|()^$*+?\[\]{}]*)""")

    /** 用户空间放行区前缀。 */
    private val AUTO_FREE_ZONES = listOf("/sdcard", "/storage/emulated", "/data/data/com.KAI.ai")

    /** rm 删除目标（含 -f/-r/-rf 选项）。 */
    private val AUTO_RM_TARGETS = Regex("""(?<!\w)rm\s+((?:-\w+\s+)*)(.+)""")

    private fun inAutoFreeZone(path: String): Boolean {
        val p = path.trimEnd('.', '*', '"', '\'', ';', ',', ')', ':')
        if (p == "/dev/null" || p == "/dev/stdin" || p == "/dev/stdout" || p == "/dev/stderr") return true
        return AUTO_FREE_ZONES.any { p == it || p.startsWith(it + "/") || p.startsWith(it) }
    }

    /** rm 深度门槛：绝对路径目标 ≥3 段（/sdcard/Download/x）；浅层整体删除要问。 */
    private fun rmTargetsDeepEnough(scanText: String): Boolean {
        AUTO_RM_TARGETS.findAll(scanText).forEach { m ->
            val opts = m.groupValues[1]
            val targets = m.groupValues[2].trim()
            // 相对路径目标：只删具体文件名放行；"." / ".." / 通配大范围 → 拦
            if (!targets.startsWith("/")) {
                val first = targets.split(Regex("\\s+")).firstOrNull { it.isNotBlank() } ?: return@forEach
                if (first == "." || first == ".." || first.startsWith("./..") || first == "*" || first == "./*") {
                    return false
                }
                return@forEach
            }
            // -r（递归删目录）与单文件删除风险不同（BLOCKED-BY=rm-shallow 实测：
            // 模型删自己会话工作区里的测试产物也被问）。放行面**只扩到 KAI 自己的
            // 会话工作区**（模型自建自删的内部操作）；/sdcard 用户空间的删除维持
            // "删文件要问"（用户拍板语义，CommandRiskTest 锁定）。
            // 带 -r/-R → 一律 ≥3；无 -r 且目标在 KAI 私有区 → ≥2。
            val recursive = Regex("""-[a-zA-Z]*[rR]""").containsMatchIn(opts)
            val minDepth = if (recursive) 3 else 3
            targets.split(Regex("\\s+")).filter { it.startsWith("/") }.forEach { t ->
                val depth = t.trimEnd('/', '*', '.').split('/').count { it.isNotBlank() }
                val kaiWorkspace = t.startsWith("/storage/emulated/0/Android/data/com.KAI.ai") ||
                    t.startsWith("/data/data/com.KAI.ai")
                val effectiveMin = if (!recursive && kaiWorkspace) 2 else minDepth
                // /sdcard/Download/x = 3 段放；rm -rf /sdcard（1 段）/ /sdcard/*（2 段带*）= 浅层整体删除 → 拦。
                // rm /sdcard/Download/*.py 删的是目录里的文件（trimEnd(*) 后 3 段）→ 放。
                if (depth < effectiveMin) return false
            }
        }
        return true
    }

    /**
     * AUTO 档智能放行判定（纯函数）。
     *
     * @return true = 这条 DANGEROUS 级命令在用户空间内、可重来、无硬拦标记 → 不问。
     * 任何一条不满足都返回 false（保守：判不了就问，宁可多问不放过）。
     */
    fun autoTierSmartApprove(command: String, workdir: String? = null): Boolean {
        // 拦截点诊断：每个 return false 带标记打到 logcat（KaiAutoApprove），
        // 密度实测时能直接看到"这条命令死在第几关"，不用逐个猜（2026-11-18）。
        fun fail(tag: String, c: String = command): Boolean {
            runCatching { android.util.Log.d("KaiAutoApprove", "BLOCKED-BY=$tag cmd=${c.take(400)}") }
            return false
        }
        // ⓪ 只读命令替换（2026-11-18 日常任务实测连弹 5 卡的根因，自主修复）：
        // `n=$(sed -n 's/…/p' f)` 这类全只读取值链，替换体逐段白名单证明（AUTO 不放 su）
        // 后**剥离**再走下面全部硬拦——证不了（写动词/解释器/嵌套）整条不放。
        val scanRaw = normalizeForScan(command)
        if (!substitutionsReadonly(scanRaw, depth = 0, allowSu = false)) return fail("subst-body")
        val scan = stripSubstitutions(scanRaw)
        if (scan.contains("$(") || scan.contains("`")) return fail("subst-nested") // 嵌套/未闭合剥不干净 → 不放
        // 诊断日志（2026-11-18 密度实测：无此日志时 AUTO 层放行与否是盲区，只能猜；
        // runCatching：纯 JVM 单测里 android.util.Log 未 mock 会抛异常炸掉全部调用方）
        runCatching {
            android.util.Log.d("KaiAutoApprove", "skip-check cmd=${command.take(160)}")
        }
        // ① 全文硬拦：SEVERE 动词（含载荷）/ 系统区域 / 他人私有数据 / 外传 / 提权
        if (AUTO_HARD_BLOCK.containsMatchIn(scan)) return fail("hard-block", scan)
        if (AUTO_SYSTEM_AREAS.any { scan.contains(it) }) return fail("sys-area", scan)
        if (AUTO_OTHERS_PRIVATE.containsMatchIn(scan)) return fail("others-private", scan)
        if (AUTO_EXFIL_TOOLS.containsMatchIn(scan)) return fail("exfil", scan)
        if (AUTO_PRIV_ESC.containsMatchIn(scan)) return fail("priv-esc", scan)
        // ①+ 解码管道（base64/xxd）：解码后的载荷静态不可见，`echo cm0=|base64 -d|sh`
        // 这类注入攻击形态恒不放行（切段后每段看着无害，拼起来是任意代码）。
        if (Regex("""(?<!\w)(base64|xxd)\b""").containsMatchIn(scan)) return fail("decode-pipe", scan)
        // ①+ 直接执行本机文件（./payload、/sdcard/x.sh 不经解释器直执行）：二进制载荷
        // 完全不可审计，恒不放行（与 sh evil.sh 同语义）。
        if (LOCAL_EXEC.containsMatchIn(scan)) return fail("local-exec", scan)
        // ①+ find -exec/-execdir：能执行任意程序（含 cp/tee），同上恒不放行。
        if (FIND_EXEC.containsMatchIn(scan)) return fail("find-exec", scan)
        // ② 工作目录必须在放行区（相对路径的落点由它决定；null=默认工作区，视为用户空间）
        val wd = ShellTools.normalizeRootPath(workdir)
        if (wd != null && !inAutoFreeZone(wd)) return fail("workdir", wd ?: "")
        // ③ 命令里的每个绝对路径都在放行区
        AUTO_PATH_TOKEN.findAll(scan).forEach { m ->
            val p = m.groupValues[1]
            if (p.length > 1 && !inAutoFreeZone(p)) return fail("path-token", p)
        }
        // ④ rm 深度门槛（浅层整体删除要问）
        if (!rmTargetsDeepEnough(scan)) return fail("rm-shallow", scan)
        // ⑤ 解释器执行**脚本文件**（内容不可审计）→ 问。只放载荷可见的形态：
        // -c "code" / - (stdin/heredoc，代码就在命令文本里可全文扫)。
        // `sh /sdcard/evil.sh` / `python3 x.py` 这类执行文件保持问——脚本内容静态扫不到，
        // 模型被提示注入诱导执行下载脚本是 AUTO 档的核心威胁（真机测试用例锁定）。
        for (seg in chainSegments(command)) {
            val s = normalizeForScan(seg).trim()
            val m = Regex(
                """^(?:\S*/)?(sh|bash|zsh|dash|python\d*|perl|ruby|node|php|lua)\s+(.+)""",
            ).find(s) ?: continue
            val first = m.groupValues[2].trim().split(Regex("\\s+"))
                .firstOrNull { it.isNotBlank() } ?: continue
            if (!first.startsWith("-")) return fail("interp-file", s)
        }
        return true
    }

    // 兼容旧调用（测试与旧代码）：
    fun assessLegacyNeedsConfirm(command: String): Boolean = assess(command).level != RiskLevel.SAFE

    // ---------- 供 [ReverseRelax]（逆向档放宽）复用的 internal 访问器 ----------

    internal fun scanText(command: String): String = normalizeForScan(command)

    internal fun hasMutatingWord(scan: String): Boolean = MUTATING_CALL.containsMatchIn(scan)

    /** 段级只读（公开版）：su -c 载荷/探测循环体的只读判定。 */
    fun segmentProvablyReadOnlyPublic(segment: String): Boolean = isProvablyReadOnly(segment)

    // ---------- 只读命令替换证明（AUTO 档与逆向档共用，2026-11-18） ----------
    //
    // 背景：模型验收/侦察链最常用 `n=$(sed -n 's/…/p' f)` / `APK=$(pm path x|cut …)`
    // 取值。$() 内容运行时才展开，静态"见 $() 就拒"会把这类**全只读**链整条打危险——
    // 日常任务实测连弹 5 卡全在这一种形态上。规则：替换体**逐段**过白名单证明
    // （AUTO 档不放 su——提权是它的硬拦项），证明通过就剥离替换再判正文；
    // 证不了（写动词/解释器/嵌套超两层）→ 整条不放，交审批。

    /** `$(…)` / 反引号 的替换体（括号允许嵌套一层——sed 的 `\(` 转义组也会用到括号）。 */
    internal val SUBST = Regex("""\$\(((?:[^()]|\([^()]*\))+)\)|`([^`]+)`""")

    internal fun stripSubstitutions(scan: String): String = SUBST.replace(scan, " ")

    internal fun substitutionsReadonly(text: String, depth: Int, allowSu: Boolean): Boolean {
        if (depth > 2) return false
        val bodies = mutableListOf<String>()
        SUBST.findAll(text).forEach { bodies.add(it.groupValues[1].ifBlank { it.groupValues[2] }) }
        return bodies.all { body ->
            body.split(Regex("""[;|&\n]+"""))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .all { seg ->
                    isProvablyReadOnly(seg) ||
                        (allowSu && ReverseRelax.suSegmentReadonly(seg, depth))
                }
        }
    }
}

/**
 * 逆向档审批放宽（2026-11-18 用户拍板：让逆向用户少点几次"允许"）。
 *
 * 实测依据（像素危城 24 分钟逆向任务）：被问 5 次——工具探测循环×2、su×1、变量写×2，
 * 全是逆向侦察的日常形态；同样的判定下开发任务 0 打断。
 *
 * 放行范围（**只放"读"**，写/危险/不可见载荷一律不动，仍走原判定）：
 * 1. **su 包裹的只读侦察**：`su -c 'cat/ls/dumpsys/strings/readelf …'`——
 *    提载荷过逐段只读判定（`su -c 'cat x; ls y'` 也整链判）；
 * 2. **工具探测循环**：`for c in python3 node…; do command -v/which $c …`——
 *    纯存在性探测；循环体必须无写动词、无重定向、无 SEVERE 词。
 *
 * 逆向档是用户显式选择（有免责声明），只读取侦放宽与档位语义一致；
 * `su -c 'reboot'` / 探测循环里夹写操作 → 不放宽，照问。
 */
object ReverseRelax {

    /** `su [-选项] -c '载荷'`（引号或裸文本到行尾/链分隔）。 */
    private val SU_C = Regex("""(?<!\w)su\s+(?:-\w+\s+)*-c\s+(?:'([^']*)'|"([^"]*)"|([^\n;&|]+))""")

    /** `for v in …; do command -v|which|type …` 存在性探测循环。 */
    private val PROBE_LOOP = Regex("""for\s+\w+\s+in\s+[\w. /-]+;\s*do\s+(?:command\s+-v|which|type)\b""")

    /** 写文件重定向（`2>/dev/null` 丢弃不算；占有型量词防回溯绕过前瞻，同 WRITES_TO_FILE）。 */
    private val WRITES = Regex("""\d*>{1,2}+\s*+(?!/dev/null)[^&\s|;)]""")

    fun canRelax(command: String): Boolean {
        val scan = CommandRisk.scanText(command)
        // 命令替换：共享证明（逆向档 allowSu=true），见 CommandRisk.substitutionsReadonly
        if (!CommandRisk.substitutionsReadonly(scan, depth = 0, allowSu = true)) return false
        val clean = CommandRisk.stripSubstitutions(scan)
        // 嵌套/未闭合的替换剥不干净 → 判不了就不放
        if (clean.contains("$(") || clean.contains("`")) return false
        if (CommandRisk.hasMutatingWord(clean)) return false
        if (WRITES.containsMatchIn(clean)) return false
        // ① 工具探测循环 / 纯探测链：形态匹配即放（变量引用 $c 不是命令替换，用原文判）
        if (PROBE_LOOP.containsMatchIn(scan) || isProbeChain(scan)) return true
        // ② su -c 载荷只读
        SU_C.findAll(clean).forEach { m ->
            val inner = m.groupValues[1].ifBlank { m.groupValues[2].ifBlank { m.groupValues[3] } }
            if (inner.isBlank() || !innerReadonly(inner)) return false
        }
        if (SU_C.containsMatchIn(clean)) return true
        // ③ 无 su 时正文全段只读（echo $(只读)/cat 链等侦察形态）也放：
        // 逐段过白名单证明或 dumpsys 特例；写动词段/非白名单段（am/curl/…）不放
        return clean.split(Regex("""[;|&\n]+"""))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .all { seg ->
                CommandRisk.segmentProvablyReadOnlyPublic(seg) || innerReadonly(seg)
            }
    }

    /**
     * 这一段是否是 `su -c 只读载荷` 形态（替换体里常见：$(su -c pm path x | cut …)）。
     * internal：CommandRisk.substitutionsReadonly(allowSu=true) 回调。
     */
    internal fun suSegmentReadonly(seg: String, depth: Int): Boolean {
        val m = SU_C.find(seg) ?: return false
        val inner = m.groupValues[1].ifBlank { m.groupValues[2].ifBlank { m.groupValues[3] } }
        return !inner.isBlank() &&
            CommandRisk.substitutionsReadonly(inner, depth + 1, allowSu = true) &&
            innerReadonly(inner)
    }

    /** 整条命令的每一段都是 `command -v` / `which` / `type` 开头的存在性探测。 */
    private fun isProbeChain(scan: String): Boolean {
        val segs = scan.split(Regex("""[;|&\n]+""")).map { it.trim() }.filter { it.isNotEmpty() }
        if (segs.isEmpty()) return false
        val head = Regex("""^(?:command\s+-v|which|type)\s+\S""")
        return segs.all { head.containsMatchIn(it) }
    }

    /**
     * su 载荷只读判定。dumpsys 是白名单外的侦察命令（有 `dumpsys battery set` 写形态，
     * 全局白名单不敢收）：这里只放"不带 set 子命令"的纯 dump，等价改写成 dump 再走标准证明。
     */
    private fun innerReadonly(inner: String): Boolean {
        // 替换体已在顶层 substitutionsReadonly 逐段证明过，这里剥掉再判剩余部分
        //（否则 `su -c 'echo $(pm path x)'` 会被 isProvablyReadOnly 的 $() 检查误拒）
        val bare = CommandRisk.stripSubstitutions(inner)
        if (CommandRisk.segmentProvablyReadOnlyPublic(bare)) return true
        if (!Regex("""(?<!\w)dumpsys\b""").containsMatchIn(bare)) return false
        if (Regex("""\bset\b""").containsMatchIn(bare)) return false
        val rewritten = bare.replace(Regex("""(?<!\w)dumpsys\b"""), "dump")
        return CommandRisk.segmentProvablyReadOnlyPublic(rewritten)
    }
}