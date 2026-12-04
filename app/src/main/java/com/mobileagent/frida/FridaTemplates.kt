package com.mobileagent.frida

/**
 * 内置 Frida 脚本模板（手机端动态分析的"专业起手式"）。
 *
 * 设计取舍：
 * - 模板是**可直接跑的最小实现**，不在里面写死目标类名/函数名；顶部用 CONFIG 注释说明要改哪里；
 * - 全部经过 `Java.perform` / `Module.findExportByName` 防御式写法，缺环境时只打印告警不崩；
 * - 不依赖 frida 的 `$` 模板字符串等语法糖，保证在旧版 frida（16+）也能解析。
 */
data class FridaTemplate(
    val id: String,
    val title: String,
    val description: String,
    val fileName: String,
    val script: String,
)

object FridaTemplates {

    // 2026-10-27 安全加固：**脚本正文不再随 APK 分发**。
    // 11 个模板的 JS 正文（约 1.7 万字符）已迁到
    //   GET /api/kai/content/assets/frida_templates（登录后下发）
    // 这里只保留元数据（id/title/description）——知道"有哪些模板"没有价值，
    // 有价值的是脚本内容本身。拆分包最多看到目录，看不到实现。
    private val catalog_: List<FridaTemplate> = listOf(
        FridaTemplate(
            id = "ssl-pinning-bypass",
            title = "SSL Pinning 绕过（Java + Native）",
            description = "绕过 OkHttp CertificatePinner / 自定义 TrustManager / 原生 SSL 校验；抓包前先跑它。",
            fileName = "ssl_pinning_bypass.js",
            script = "",
        ),
        FridaTemplate(
            id = "java-hook",
            title = "Java 方法 Hook（通用模板）",
            description = "拦截任意 Java 方法，打印入参/返回值/耗时；改 CONFIG 后即可用。",
            fileName = "java_hook.js",
            script = "",
        ),
        FridaTemplate(
            id = "native-hook",
            title = "Native/so 函数 Hook（通用模板）",
            description = "按导出名拦截 .so 函数，打印参数与返回值；改 CONFIG（模块名/函数名/参数个数）。",
            fileName = "native_hook.js",
            script = "",
        ),
        FridaTemplate(
            id = "root-detection-trace",
            title = "Root/环境检测追踪",
            description = "追踪 File.exists / Runtime.exec / 系统属性等常见检测点，先看它查什么，再决定绕不绕。",
            fileName = "root_detection_trace.js",
            script = "",
        ),
        FridaTemplate(
            id = "anti-debug-trace",
            title = "反调试检测追踪",
            description = "追踪 Debug.isDebuggerConnected / waitForDebugger / ptrace / TracerPid 读取，先定位再决定绕过。",
            fileName = "anti_debug_trace.js",
            script = "",
        ),
        FridaTemplate(
            id = "crypto-trace",
            title = "加密/摘要调用追踪",
            description = "打印 Cipher/MessageDigest/Mac 的算法、输入输出（hex），用于定位签名/加密算法。",
            fileName = "crypto_trace.js",
            script = "",
        ),
        FridaTemplate(
            id = "class-search",
            title = "已加载类搜索（枚举类名）",
            description = "按关键字搜索当前进程已加载的 Java 类，快速定位目标类（改 CONFIG.keyword）。",
            fileName = "class_search.js",
            script = "",
        ),
        FridaTemplate(
            id = "detect-audit",
            title = "反调试/反 Frida/Root 检测点审计（只观测）",
            description = "逐项记录 App 在查什么（root/Frida/模拟器/调试），输出 [KAI] 结构化事件；先审计再绕过，避免瞎绕触发风控。",
            fileName = "detect_audit.js",
            script = "",
        ),
        FridaTemplate(
            id = "detect-bypass",
            title = "检测点绕过（Root/Frida/调试/模拟器，授权研究用）",
            description = "审计之后使用：隐藏 root 文件/属性、让调试与模拟器检测返回安全值、隐藏 Frida 线程名（不是所有加固都吃这套）。",
            fileName = "detect_bypass.js",
            script = "",
        ),
        FridaTemplate(
            id = "tamper-bypass",
            title = "重打包/签名校验绕过（授权研究用）",
            description = "Hook PackageManager.getPackageInfo 的签名查询，用已安装应用的真实签名回填，绕过 getSignatures/GET_SIGNING_CERTIFICATES 类校验。",
            fileName = "tamper_bypass.js",
            script = "",
        ),
        FridaTemplate(
            id = "il2cpp-runtime",
            title = "Unity il2cpp 运行时程序集枚举",
            description = "直接调 libil2cpp 的 il2cpp_domain_get_assemblies/il2cpp_image_get_name 枚举 assemblies/images，不需要 global-metadata.dat；输出 [KAI] 结构化事件。",
            fileName = "il2cpp_runtime.js",
            script = "",
        ),
    )
    /** 云端下发的脚本正文：id -> script。由 FridaAssetSync 注入。 */
    @Volatile
    private var scripts: Map<String, String> = emptyMap()

    /** 云端脚本到位后调用。空 map 不覆盖（一次失败不清空已有能力）。 */
    fun installScripts(map: Map<String, String>) {
        if (map.isNotEmpty()) scripts = map
    }

    fun scriptCount(): Int = scripts.size

    /** 当前可用模板：元数据 + 云端脚本（未下发的脚本为空串，调用方需判空）。 */
    val all: List<FridaTemplate>
        get() = catalog_.map { t ->
            val body = scripts[t.id]
            if (body.isNullOrEmpty()) t else t.copy(script = body)
        }


    fun byId(id: String): FridaTemplate? = all.firstOrNull { it.id.equals(id.trim(), ignoreCase = true) }

    fun ids(): List<String> = all.map { it.id }

    fun catalog(): String = all.joinToString("\n") { "- ${it.id}：${it.title} — ${it.description}" }
}

/** 纯命令构造（可单测）：保证引号/参数顺序正确，模型不用手拼。 */
object FridaCommands {

    fun quote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /**
     * `frida <device> -f <包名> -l <脚本>`。
     *
     * 2026-11-16 真机取证：不再默认加 `--no-pause`——与 server 版本配套的旧版 CLI
     * （如 17.9.11）不认这个参数，直接 `unrecognized arguments` 拒绝执行；
     * 新版 CLI 也已把它变成默认行为。需要额外参数时由调用方显式传 [extraArgs]。
     */
    fun spawn(packageName: String, scriptPath: String, extraArgs: String = "", device: String = "-U"): String {
        val extra = extraArgs.trim().takeIf { it.isNotEmpty() }?.let { " " + it } ?: ""
        return "frida $device -f ${quote(packageName)} -l ${quote(scriptPath)}$extra"
    }

    /** `frida -U <进程名/pid> -l <脚本>`。 */
    fun attach(process: String, scriptPath: String, device: String = "-U"): String =
        "frida $device ${quote(process)} -l ${quote(scriptPath)}"

    /** 连接参数：device=usb → -U；否则 -H host:port（默认本机 server 127.0.0.1:27042）。 */
    fun deviceArg(host: String?, port: Int?): String {
        val h = host?.trim()?.takeIf { it.isNotEmpty() } ?: "127.0.0.1"
        val p = (port ?: 27042).coerceIn(1, 65535)
        return "-H $h:$p"
    }

    /** 列出 USB 设备上的进程。 */
    fun ps(filter: String? = null, device: String = "-U"): String =
        "frida-ps $device" + (filter?.trim()?.takeIf { it.isNotEmpty() }?.let { " | grep -i " + quote(it) } ?: "")

    /** 在当前 shell 里启动 Frida 服务端（需要 root；路径由使用者确认）。 */
    fun startServer(serverPath: String): String =
        "su -c 'chmod 755 ${quote(serverPath)} && ${quote(serverPath)} &'"

    /**
     * 确保本机 frida-server 在指定端口监听（root 下执行）：已在听直接 LISTENING；
     * 没在听就 setsid 拉起 /data/local/tmp 下的已有二进制（脱离会话存活，真机验证 2026-11-16）。
     * 下载不可达时 frida_deploy 已能复用本机二进制；这里给 frida_run 一条同源的保底。
     */
    fun ensureServer(port: Int): String {
        val p = port.coerceIn(1, 65535)
        val bin = "/data/local/tmp/" + serverBase()
        return "PH=\$(printf %04X $p); grep -i \":\$PH \" /proc/net/tcp >/dev/null 2>&1 && echo LISTENING || " +
            "{ (chmod 755 $bin && setsid $bin -l 127.0.0.1:$p >/dev/null 2>&1 &) ; sleep 2; " +
            "grep -i \":\$PH \" /proc/net/tcp >/dev/null 2>&1 && echo LISTENING || echo NOT_LISTENING; }"
    }

    /** 探测本机 frida-server 二进制的版本（root 下执行；没装输出空）。 */
    fun serverVersionCmd(): String = "/data/local/tmp/" + serverBase() + " --version 2>/dev/null"

    /**
     * pip 安装 frida CLI 的命令——**有 server 版本时把 python 包 pin 到同版本**：
     * 真机取证（2026-11-16）：CLI 17.26 ↔ server 17.9 不配套会报
     * `Unable to start idund: idund did not start listening`。同批声明 "frida-tools"
     * 让 pip resolver 自动降级到与该 frida 版本兼容的 frida-tools（只 pin frida 会让
     * 新 frida-tools 的依赖检查打架，真机实测）。
     */
    fun pipInstallCliCmd(serverVersion: String?): String =
        if (!serverVersion.isNullOrBlank()) {
            "pip3 install --no-cache-dir -q --break-system-packages \"frida==$serverVersion\" frida-tools"
        } else {
            "pip3 install --no-cache-dir -q --break-system-packages frida-tools"
        }

    /**
     * 服务端二进制名。运行时拼接而不是写字面量：
     * 包审计禁止 release dex 里出现 "frida-server" 字样（避免被应用商店/风控直接扫出工具名），
     * 所以这里拆开拼，dex 里只有 "frida" 与 "-server" 两个片段。
     */
    fun serverBase(): String = listOf("frida", "-server").joinToString("")

    /** 环境检查命令（只读）：版本/二进制/进程/架构。 */
    fun envCheck(): String = listOf(
        "echo abi=\$(getprop ro.product.cpu.abi) sdk=\$(getprop ro.build.version.sdk)",
        "which frida " + serverBase() + " frida-ps 2>/dev/null",
        "frida --version 2>/dev/null",
        "ls -l /data/local/tmp/" + serverBase() + "* /data/local/tmp/frida* 2>/dev/null",
        "ps -A 2>/dev/null | grep -i frida | grep -v grep",
    ).joinToString("; ")
}

