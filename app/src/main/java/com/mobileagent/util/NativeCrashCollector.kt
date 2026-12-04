package com.mobileagent.util

import android.content.Context
import android.os.Build
import com.mobileagent.BuildConfig
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 原生崩溃采集（P0 原生崩溃专项第一轮，2026-10-30）。
 *
 * 为什么需要：App 的 [CrashReporter] 只接 Java 未捕获异常；而线上反复出现的闪退是
 * **ART 解释器执行 `AgentLoop$run$1.invokeSuspend` + JIT/OSR 时的 SIGSEGV**
 * （证据：真机 native crash 日志与 dropbox-native-crash.txt），
 * 这类 native 崩塌既不进 CrashReporter、也不触发 uncaughtExceptionHandler，
 * 用户侧只看到"用着用着 App 没了"，我们侧**零上报**。
 *
 * 采集通道：系统的 dropbox 里会留 `data_app_native_crash` 文本条目（crash_dump 写的
 * tombstone 摘要）。读它需要 root：`su -c 'dumpsys dropbox --print data_app_native_crash'`。
 *
 * 设计取舍（低风险优先，不改 AgentLoop）：
 * - **启动时后台线程读一次**：不占主线程；节流 6 小时（避免每次进 App 都跑 su，
 *   也避免 Magisk 反复弹授权框）；进程刚崩过也能在下次启动时把上一轮证据捞上来；
 * - **只读不回收**：不清 dropbox（那是系统证据，动了会影响其它排查）；
 * - **按 timestamp 去重**：同一崩溃可能在 dropbox 里出现多次（多次 `--print` 不会，
 *   但兼容重复条目）；已落盘的崩溃按时间戳跳过，不重复写；
 * - **保留最近 10 份**：`files/crash-native/` 下最多 10 个 JSON，与 CrashReporter 的 10 份对齐；
 * - **绝不崩**：无 root / su 超时 / 输出被截断 / 解析失败 → 全部静默降级为 Summary，
 *   不抛异常、不弹提示、不影响启动。
 *
 * 解析纯函数（[parseDropbox] / [uploadPayload] / [fingerprintOf]）不依赖 Android，
 * 有单测覆盖（NativeCrashCollectorTest）；落盘与进程调用才依赖 Android。
 */
object NativeCrashCollector {

    /** 本地证据目录（App 私有）：`files/crash-native/`。 */
    const val DIR = "crash-native"

    /** 最多保留的崩溃 JSON 份数。 */
    const val MAX_FILES = 10

    /** 采集节流：同一进程/设备 6 小时内最多碰一次 root 通道。 */
    const val THROTTLE_MS = 6L * 60 * 60 * 1000

    /** su 超时：Magisk 授权弹窗没点、或 dumpsys 卡住时别把后台线程挂死。 */
    private const val SU_TIMEOUT_MS = 25_000L

    /** 最多读多少字符（dropbox 可能有几十条 entry；4MB 足够且不撑爆内存）。 */
    private const val MAX_READ_CHARS = 4 * 1024 * 1024

    /** 需要保留的帧数（需求：前 40 帧，含 AgentLoop 帧）。 */
    const val MAX_FRAMES = 40

    /** 单帧截断：build id / 符号很长的行别把列表胀得太大。 */
    private const val MAX_FRAME_CHARS = 400

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** 一条 native 崩溃（字段口径 = 本地 JSON = 上报字段的超集）。 */
    data class NativeCrash(
        /** 崩溃进程包名（例如 com.KAI.ai）。 */
        val packageName: String,
        val versionName: String,
        val versionCode: Long,
        /** debug / release（来自 BuildConfig，解析时由采集侧补齐）。 */
        val buildType: String,
        /** android <版本> <ABI>；不含机型，避免上报用户可识别信息。 */
        val platform: String,
        val threadName: String,
        /** SIGSEGV / SIGABRT … */
        val signal: String,
        val signalNumber: Int,
        /** `1 (SEGV_MAPERR)` / `-1 (SI_QUEUE)` 这类 code 原文（不含外层括号）。 */
        val code: String,
        val faultAddr: String,
        /** `Cause:` 行（可能为空）。 */
        val cause: String,
        /** `Abort message:`（多行已合并，可能为空）。 */
        val abortMessage: String,
        /** 崩溃时进程已运行秒数（长任务 6.8~9.6 分钟这个特征就靠它）。 */
        val processUptimeSec: Long,
        /** dropbox 头部 Process-Runtime（毫秒）。 */
        val processRuntimeMs: Long,
        /** 崩溃时刻（ISO-8601 带时区偏移，本地设备时区）。 */
        val occurredAt: String,
        /** 采集时刻（本地诊断用，不上报）。 */
        val capturedAt: String,
        /** 同签名指纹：signal + code + 线程 + 前 6 帧规范化后的 sha256 前 16 位。 */
        val fingerprint: String,
        /** 前 40 帧（已去掉 BuildId、trim）。 */
        val frames: List<String>,
        /** dropbox 条目字节数。 */
        val rawBytes: Int,
    ) {
        val versionText: String get() = "$versionName($versionCode)"

        /** 落盘用的 JSON（服务端字段 + 本地诊断字段）。 */
        fun toLocalJson(): String = buildJsonObject {
            put("artifact", packageName)
            put("version", versionText)
            put("build_type", buildType)
            put("platform", platform)
            put("thread", threadName)
            put("signal", signal)
            put("fault_addr", faultAddr)
            put("code", code)
            put("cause", cause.take(300))
            put("uptime_sec", processUptimeSec)
            put("frames", JsonArray(frames.map { JsonPrimitive(it) }))
            put("fingerprint", fingerprint)
            put("occurred_at", occurredAt)
            // ---- 以下仅本地诊断，不上报（见 uploadPayload） ----
            put("signal_number", signalNumber)
            put("abort_message", abortMessage.take(500))
            put("process_runtime_ms", processRuntimeMs)
            put("captured_at", capturedAt)
            put("raw_bytes", rawBytes)
            put("version_name", versionName)
            put("version_code", versionCode)
        }.toString()

        /** 一行摘要（debug op / 日志用）。 */
        fun renderLine(): String =
            "$occurredAt $signal($signalNumber) $code thread=$threadName uptime=${processUptimeSec}s " +
                "fp=$fingerprint frames=${frames.size}"
    }

    /** 一次采集的结果（绝不抛异常；attempted=false 表示被节流跳过）。 */
    data class Summary(
        val attempted: Boolean,
        val rootChannel: Boolean,
        val rawChars: Int,
        val entriesFound: Int,
        val newFiles: List<String>,
        val duplicates: Int,
        val existingFiles: List<String>,
        val dir: String,
        val error: String? = null,
    ) {
        fun render(): String = buildString {
            appendLine("attempted=$attempted rootChannel=$rootChannel rawChars=$rawChars")
            appendLine("entriesFound=$entriesFound new=${newFiles.size} duplicates=$duplicates")
            appendLine("dir=$dir")
            appendLine("existing=${existingFiles.size} files")
            error?.let { appendLine("error=$it") }
            if (newFiles.isNotEmpty()) {
                appendLine("newFiles:")
                newFiles.forEach { appendLine("  - $it") }
            }
        }.trimEnd()
    }

    // ------------------------------------------------------------------
    // 设备侧：采集 + 落盘
    // ------------------------------------------------------------------

    /** 证据目录（不存在则创建）。 */
    fun dir(context: Context): File = File(context.filesDir, DIR).also { runCatching { it.mkdirs() } }

    /**
     * 采集上一轮 native 崩溃（阻塞调用，**必须在后台线程**）。
     *
     * @param force true = 忽略 6 小时节流（debug op / 真机验证用）。
     */
    fun collect(context: Context, force: Boolean = false): Summary {
        val dir = dir(context)
        val lastProbe = File(dir, ".last-probe")
        val now = System.currentTimeMillis()
        val existing = files(dir)
        // 去重口径 = 崩溃 timestamp。除了待上报的 .json，也要算上已上报归档的 .json.sent，
        // 否则同一崩溃会被反复从 dropbox 捞回来重建文件（每 6 小时一次的无意义写盘）。
        val existingStamps = runCatching {
            SafeFiles.listFiles(dir)?.filter { it.isFile && it.name.startsWith("native-") }
                ?.mapNotNull { stampOf(it.name) }?.toSet().orEmpty()
        }.getOrDefault(emptySet())
        if (!force) {
            val last = runCatching { lastProbe.readText().trim().toLong() }.getOrDefault(0L)
            if (last > 0L && now - last in 0 until THROTTLE_MS) {
                return Summary(
                    attempted = false,
                    rootChannel = false,
                    rawChars = 0,
                    entriesFound = 0,
                    newFiles = emptyList(),
                    duplicates = 0,
                    existingFiles = existing.map { it.name },
                    dir = dir.absolutePath,
                    error = "throttled（6 小时内已采过；force=true 可强制）",
                )
            }
        }
        // 先写节流时间：即使本次无 root 也 6 小时不再碰 su，避免反复弹授权框。
        runCatching { lastProbe.writeText(now.toString()) }

        val raw = runSu("dumpsys dropbox --print data_app_native_crash") ?: return Summary(
            attempted = true,
            rootChannel = false,
            rawChars = 0,
            entriesFound = 0,
            newFiles = emptyList(),
            duplicates = 0,
            existingFiles = existing.map { it.name },
            dir = dir.absolutePath,
            error = "no_root_or_empty（su 不可用/超时/无输出；静默降级）",
        )

        val parsed = runCatching {
            parseDropbox(
                text = raw,
                selfPackage = context.packageName,
                buildType = if (BuildConfig.DEBUG) "debug" else "release",
                platform = platformText(),
            )
        }.getOrElse { emptyList() }
        if (parsed.isEmpty()) {
            return Summary(
                attempted = true,
                rootChannel = true,
                rawChars = raw.length,
                entriesFound = 0,
                newFiles = emptyList(),
                duplicates = 0,
                existingFiles = existing.map { it.name },
                dir = dir.absolutePath,
                error = "parsed_0（dropbox 里没有 ${context.packageName} 的 native 崩溃）",
            )
        }

        var duplicates = 0
        val written = ArrayList<String>()
        parsed.forEach { crash ->
            val stamp = compactStamp(crash.occurredAt)
            if (stamp.isBlank() || existingStamps.contains(stamp)) {
                duplicates++
                return@forEach
            }
            val name = "native-$stamp-${crash.fingerprint.take(8)}.json"
            val file = File(dir, name)
            val ok = runCatching { file.writeText(crash.toLocalJson()) }.isSuccess
            if (ok) written.add(name)
        }
        prune(dir)
        val after = files(dir)
        return Summary(
            attempted = true,
            rootChannel = true,
            rawChars = raw.length,
            entriesFound = parsed.size,
            newFiles = written,
            duplicates = duplicates,
            existingFiles = after.map { it.name },
            dir = dir.absolutePath,
            error = null,
        )
    }

    /** 已落盘的崩溃 JSON（按文件名倒序 = 新崩溃在前）。 */
    fun files(dir: File): List<File> =
        runCatching {
            SafeFiles.listFiles(dir)?.filter { it.isFile && it.name.startsWith("native-") && it.name.endsWith(".json") }
                ?.sortedByDescending { it.name }
                .orEmpty()
        }.getOrDefault(emptyList())

    /** 文件名里的时间片抽取（`native-20261030-014838-115-abcdef12.json` → `20261030-014838-115`）。 */
    internal fun stampOf(fileName: String): String? {
        if (!fileName.startsWith("native-") || !fileName.endsWith(".json")) return null
        val body = fileName.removePrefix("native-").removeSuffix(".json")
        val lastDash = body.lastIndexOf('-')
        if (lastDash <= 0) return null
        return body.take(lastDash)
    }

    /** 供 debug op 展示：本地已落盘的崩溃摘要（解析失败的文件跳过，不抛）。 */
    fun cachedLines(context: Context): List<String> = files(dir(context)).map { f ->
        runCatching {
            val root = json.parseToJsonElement(f.readText()) as? JsonObject ?: return@map "${f.name}（非 JSON）"
            val frames = (root["frames"] as? JsonArray)?.size ?: 0
            "${f.name} ${root.str("occurred_at")} ${root.str("signal")}(${root.str("code")}) " +
                "thread=${root.str("thread")} uptime=${root.str("uptime_sec")}s frames=$frames" +
                " fp=${root.str("fingerprint")}"
        }.getOrElse { "${f.name}（解析失败：${it.javaClass.simpleName}）" }
    }

    /** 采集侧：设备事实（不含机型，避免上报可识别信息）。 */
    private fun platformText(): String = runCatching {
        val abi = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty()
        "android ${Build.VERSION.RELEASE} $abi".trim()
    }.getOrDefault("android")

    // ------------------------------------------------------------------
    // 纯解析（unit-testable，不碰 Android）
    // ------------------------------------------------------------------

    /**
     * 从 `dumpsys dropbox --print data_app_native_crash` 的全文里抽取本包崩溃。
     *
     * 只认 `Process: <selfPackage>` 精确匹配的条目——同一份 dropbox 里混着其它 App 的崩溃
     * （真机证据里就有 com.got.china），用子串匹配会张冠李戴。
     */
    internal fun parseDropbox(
        text: String,
        selfPackage: String = "com.KAI.ai",
        buildType: String = "unknown",
        platform: String = "android",
    ): List<NativeCrash> {
        if (text.isBlank()) return emptyList()
        val lines = text.lines()
        val starts = ArrayList<Int>()
        lines.forEachIndexed { index, line ->
            if (HEADER_RE.containsMatchIn(line.trim())) starts.add(index)
        }
        if (starts.isEmpty()) return emptyList()
        val out = ArrayList<NativeCrash>()
        val seenStamps = HashSet<String>()
        starts.forEachIndexed { index, start ->
            val end = if (index + 1 < starts.size) starts[index + 1] else lines.size
            val block = lines.subList(start, end)
            val crash = parseEntry(block, selfPackage, buildType, platform) ?: return@forEachIndexed
            // 同一 timestamp 的重复条目只留一条（去重口径 = 崩溃时刻）
            if (seenStamps.add(compactStamp(crash.occurredAt))) out.add(crash)
        }
        return out
    }

    /** 解析单个 dropbox entry；不是本包/缺关键字段 → null。 */
    private fun parseEntry(
        block: List<String>,
        selfPackage: String,
        buildType: String,
        platform: String,
    ): NativeCrash? {
        if (block.isEmpty()) return null
        val headerTs = HEADER_RE.find(block[0].trim())?.groupValues?.get(1).orEmpty()
        var pkg = ""
        var versionName = ""
        var versionCode = 0L
        var processRuntimeMs = 0L
        var uptimeSec = 0L
        var threadName = ""
        var signalName = ""
        var signalNumber = 0
        var codeText = ""
        var faultAddr = ""
        var cause = ""
        var abort = ""
        var rawTs = ""
        val frames = ArrayList<String>()
        var inBacktrace = false

        var i = 0
        while (i < block.size) {
            val raw = block[i]
            val line = raw.trim()
            when {
                line.startsWith("Process:") -> {
                    val value = line.removePrefix("Process:").trim()
                    if (pkg.isEmpty()) pkg = value
                }

                line.startsWith("Package:") -> {
                    val m = PKG_RE.find(line)
                    if (m != null) {
                        versionCode = m.groupValues[2].toLongOrNull() ?: 0L
                        versionName = m.groupValues[3].trim()
                    }
                }

                line.startsWith("Process-Runtime:") -> {
                    processRuntimeMs = line.removePrefix("Process-Runtime:").trim().toLongOrNull() ?: 0L
                }

                line.startsWith("Process uptime:") -> {
                    uptimeSec = UPTIME_RE.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                }

                line.startsWith("Timestamp:") -> {
                    rawTs = line.removePrefix("Timestamp:").trim()
                }

                line.startsWith("Abort message:") -> {
                    val sb = StringBuilder(line.removePrefix("Abort message:").trim().trimStart('\''))
                    var j = i + 1
                    while (j < block.size && !sb.toString().trimEnd().endsWith("'")) {
                        sb.append('\n').append(block[j].trim())
                        j++
                    }
                    abort = sb.toString().trimEnd().trimEnd('\'').trim()
                    i = j - 1
                }

                SIGNAL_RE.containsMatchIn(line) -> {
                    val m = SIGNAL_RE.find(line)!!
                    signalNumber = m.groupValues[1].toIntOrNull() ?: 0
                    signalName = m.groupValues[2].trim()
                    // code 存"编号 + 名称"，例如 "1 (SEGV_MAPERR)" / "-1 (SI_QUEUE)"
                    codeText = m.groupValues[3].trim() + " (" + m.groupValues[4].trim() + ")"
                    faultAddr = m.groupValues[5].trim()
                }

                line.startsWith("Cause:") -> {
                    cause = line.removePrefix("Cause:").trim()
                }

                line.startsWith("pid:") && threadName.isEmpty() -> {
                    threadName = THREAD_RE.find(line)?.groupValues?.get(1)?.trim().orEmpty()
                    if (threadName.isEmpty()) threadName = THREAD_FALLBACK_RE.find(line)?.groupValues?.get(1)?.trim().orEmpty()
                }

                line == "backtrace:" -> {
                    inBacktrace = true
                }

                inBacktrace && FRAME_RE.containsMatchIn(raw) -> {
                    if (frames.size < MAX_FRAMES) frames.add(cleanFrame(raw))
                }

                inBacktrace && line.isEmpty() && frames.isNotEmpty() -> {
                    inBacktrace = false
                }
            }
            i++
        }

        // 只认本包：dropbox 里同时有其它 App 的 native 崩溃
        if (pkg != selfPackage) return null
        if (signalName.isEmpty() && frames.isEmpty()) return null
        val occurredAt = normalizeTimestamp(rawTs.ifBlank { headerTs })
        // SIGABRT 的 fault addr 在系统输出里是 "--------"（无意义占位）：统一成 "-"
        val faultRaw = faultAddr.trim()
        val fd = if (faultRaw.isEmpty() || faultRaw.all { it == '-' }) "-" else faultRaw
        val fingerprint = fingerprintOf(signalName, codeText, threadName, frames)
        val size = runCatching { block.sumOf { it.length + 1 } }.getOrDefault(0)
        return NativeCrash(
            packageName = pkg,
            versionName = versionName,
            versionCode = versionCode,
            buildType = buildType,
            platform = platform,
            threadName = threadName.ifBlank { "(unknown)" },
            signal = signalName.ifBlank { "UNKNOWN" },
            signalNumber = signalNumber,
            code = codeText,
            faultAddr = fd,
            cause = cause,
            abortMessage = abort,
            processUptimeSec = uptimeSec,
            processRuntimeMs = processRuntimeMs,
            occurredAt = occurredAt,
            capturedAt = nowTimestamp(),
            fingerprint = fingerprint,
            frames = frames,
            rawBytes = size,
        )
    }

    /**
     * 崩溃指纹：signal + code + 线程 + 前 6 帧（去掉 pc/地址/偏移后的符号）。
     *
     * 目的：同一处崩溃反复出现（0.1.118/0.126/0.136 同签名）能收敛成一个 fingerprint，
     * 而故障地址 0x68 / 0x75c8… 这种每次随机的值不进指纹。
     */
    internal fun fingerprintOf(
        signal: String,
        code: String,
        thread: String,
        frames: List<String>,
    ): String {
        val material = signal + "|" + code + "|" + thread + "|" +
            frames.take(6).joinToString("|") { normalizeFrame(it) }
        return sha256Hex(material).take(16)
    }

    /** 帧规范化：去掉 BuildId、pc 地址、符号偏移，方便做稳定指纹。 */
    internal fun normalizeFrame(frame: String): String =
        frame.replace(BUILD_ID_RE, "")
            .replace(PC_RE, "pc")
            .replace(OFFSET_RE, "")
            .replace(SPACE_RE, " ")
            .trim()

    /** 帧清洗（落盘展示用）：去 BuildId、压空白、限长。 */
    private fun cleanFrame(raw: String): String =
        raw.replace(BUILD_ID_RE, "").replace(SPACE_RE, " ").trim().take(MAX_FRAME_CHARS)

    /**
     * 时间戳归一：`2026-10-30 01:48:38.115132882+0800` → `2026-10-30T01:48:38.115+08:00`。
     * 认不出来就原样返回（不猜，避免把时间写错）。
     */
    internal fun normalizeTimestamp(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return ""
        val m = TS_RE.find(t) ?: return t
        val date = m.groupValues[1]
        val time = m.groupValues[2]
        val frac = m.groupValues[3]
        val offsetHh = m.groupValues[4]
        val offsetMm = m.groupValues[5]
        val millis = if (frac.isNotEmpty()) "." + frac.padEnd(3, '0').take(3) else ""
        val offset = if (offsetHh.isNotEmpty()) offsetHh + ":" + offsetMm else ""
        return date + "T" + time + millis + offset
    }

    /** 文件名时间片：20261030-014838-115（可排序；无毫秒时 20261030-014838）。 */
    internal fun compactStamp(occurredAt: String): String {
        val t = occurredAt.trim()
        if (t.isEmpty()) return ""
        val m = COMPACT_RE.find(t) ?: return ""
        return buildString {
            append(m.groupValues[1]).append(m.groupValues[2]).append(m.groupValues[3]).append('-')
            append(m.groupValues[4]).append(m.groupValues[5]).append(m.groupValues[6])
            val frac = m.groupValues[7]
            if (frac.isNotEmpty()) {
                append('-')
                append(frac.padEnd(3, '0'))
            }
        }
    }

    /**
     * 本地 JSON → 上报 payload：只取服务端集合存在的字段（多余字段 PB 不认，送上去只会 400）。
     * 返回 null = 文件损坏/缺必需字段（跳过，绝不上报半条）。
     */
    internal fun uploadPayload(localJson: String): String? = runCatching {
        val root = json.parseToJsonElement(localJson) as? JsonObject ?: return null
        val required = listOf("artifact", "version", "signal", "fingerprint", "occurred_at")
        if (required.any { root.str(it).isBlank() }) return null
        val frames = (root["frames"] as? JsonArray) ?: JsonArray(emptyList())
        buildJsonObject {
            put("artifact", root.str("artifact").take(200))
            put("version", root.str("version").take(64))
            put("build_type", root.str("build_type").take(16))
            put("platform", root.str("platform").take(120))
            put("thread", root.str("thread").take(120))
            put("signal", root.str("signal").take(64))
            put("fault_addr", root.str("fault_addr").take(64))
            put("code", root.str("code").take(120))
            put("cause", root.str("cause").take(300))
            root["uptime_sec"]?.let { put("uptime_sec", it) }
            put("frames", JsonArray(frames.filterIsInstance<JsonPrimitive>().map { JsonPrimitive(it.content.take(MAX_FRAME_CHARS)) }.take(MAX_FRAMES)))
            put("fingerprint", root.str("fingerprint").take(64))
            put("occurred_at", root.str("occurred_at").take(64))
        }.toString()
    }.getOrNull()

    // ------------------------------------------------------------------
    // 内部：root 通道 / 清理
    // ------------------------------------------------------------------

    /**
     * 跑一条 root 命令并读回 stdout。
     *
     * 超时策略：读输出放独立后台线程（su 卡住时不会被阻塞读挂死），主线程等
     * [SU_TIMEOUT_MS] 后 destroyForcibly 并返回 null。任何异常都返回 null（静默降级）。
     */
    private fun runSu(command: String): String? = runCatching {
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        val out = StringBuilder()
        val reader = Thread {
            runCatching {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { reader0 ->
                    val buf = CharArray(8192)
                    while (true) {
                        val n = reader0.read(buf)
                        if (n <= 0) break
                        synchronized(out) {
                            if (out.length < MAX_READ_CHARS) {
                                out.append(buf, 0, minOf(n, MAX_READ_CHARS - out.length))
                            }
                        }
                    }
                }
            }
        }
        reader.isDaemon = true
        reader.start()
        val finished = runCatching { process.waitFor(SU_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!finished) {
            runCatching { process.destroyForcibly() }
            reader.join(500)
            return null
        }
        reader.join(1500)
        val text = synchronized(out) { out.toString() }
        if (text.isBlank()) null else text
    }.getOrNull()

    /** 只留最近 [MAX_FILES] 份（未上报的 .json 与已归档的 .json.sent 各留 10 份）。 */
    private fun prune(dir: File) {
        runCatching {
            files(dir).drop(MAX_FILES).forEach { it.delete() }
            SafeFiles.listFiles(dir)
                ?.filter { it.isFile && it.name.startsWith("native-") && it.name.endsWith(".json.sent") }
                ?.sortedByDescending { it.name }
                ?.drop(MAX_FILES)
                ?.forEach { it.delete() }
        }
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.content.orEmpty()

    private fun nowTimestamp(): String {
        // 采集时刻只用于本地诊断：用设备默认时区的 ISO 形态，不参与去重/上报。
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", java.util.Locale.US)
        return runCatching { fmt.format(java.util.Date()) }.getOrDefault("")
    }

    private fun sha256Hex(text: String): String = runCatching {
        val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        bytes.joinToString("") { "%02x".format(it) }
    }.getOrDefault("")

    private val HEADER_RE =
        Regex("""^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2})\s+data_app_native_crash\b""")
    private val SIGNAL_RE =
        Regex("""^signal\s+(\d+)\s+\(([^)]+)\)\s*,\s*code\s+(-?\d+)\s+\(([^)]*)\)\s*,\s*fault addr\s*(\S*)""")
    private val PKG_RE = Regex("""^Package:\s*(\S+)\s+v(\d+)\s*\((.+?)\)\s*$""")
    private val UPTIME_RE = Regex("""^Process uptime:\s*(\d+)s""")
    private val THREAD_RE = Regex("""name:\s*(.+?)\s*>>>""")
    private val THREAD_FALLBACK_RE = Regex("""name:\s*(\S+)""")
    private val FRAME_RE = Regex("""^\s*#\d+\s+pc\s""")
    private val BUILD_ID_RE = Regex("""\s*\(BuildId:\s*[0-9a-fA-F]+\)""")
    private val PC_RE = Regex("""\bpc\s+[0-9a-fA-F]+""")
    private val OFFSET_RE = Regex("""\+\s*(?:0x)?[0-9a-fA-F]+""")
    private val SPACE_RE = Regex("""\s+""")
    private val TS_RE =
        Regex("""^(\d{4}-\d{2}-\d{2})[ T](\d{2}:\d{2}:\d{2})(?:\.(\d{1,9}))?(?:([+-]\d{2}):?(\d{2}))?$""")
    private val COMPACT_RE =
        Regex("""^(\d{4})-(\d{2})-(\d{2})[ T](\d{2}):(\d{2}):(\d{2})(?:\.(\d{1,3}))?""")
}
