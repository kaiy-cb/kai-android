package com.mobileagent.plugin.code

import android.content.Context
import android.util.Log
import com.mobileagent.execution.LinuxEnv
import com.mobileagent.execution.ShellExecutor
import com.mobileagent.llm.LlmToolDef
import com.mobileagent.plugin.PluginPromptBlock
import com.mobileagent.plugin.PluginRepository
import com.mobileagent.tools.AgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.util.UUID
import java.util.zip.ZipFile
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** 一个已安装代码插件的元数据（不含代码本身；代码在 files/linux/code-plugins/<id>/）。 */
@Serializable
data class CodePluginMeta(
    val id: String,
    val name: String,
    val version: String = "1.0.0",
    val enabled: Boolean = false,
    val source: String = "",
    val prompt: String = "",
    val tools: List<String> = emptyList(),
    /** 最近一次启动/加载失败原因（成功后清空）；界面只显示"运行失败"与可行动信息。 */
    val error: String? = null,
)

/** 宿主 /health 返回的单个插件。 */
@Serializable
private data class HostPlugin(
    val id: String,
    val name: String = "",
    val version: String = "1.0.0",
    val prompt: String = "",
    val tools: List<HostTool> = emptyList(),
)

@Serializable
private data class HostTool(
    val name: String,
    val description: String = "",
    val parameters: JsonObject = JsonObject(emptyMap()),
)

@Serializable
private data class HostHealth(
    val ok: Boolean = false,
    @SerialName("apiVersion") val apiVersion: Int = 0,
    val plugins: List<HostPlugin> = emptyList(),
)

/** 链接安装进度（界面只读；大仓库下载时给用户明确反馈）。 */
data class CodePluginInstallState(
    val busy: Boolean = false,
    val phase: String = "",
    val bytes: Long = 0L,
    val usingMirror: Boolean = false,
)

/**
 * 本地代码插件管理器（MVP）。
 *
 * - 插件代码在手机内置 Linux（PRoot）的 Node 宿主里运行，App 只通过 127.0.0.1 + token 调用；
 * - 启动/停止/健康检查/工具调用都在这里收口；UI 只读 [plugins] 状态；
 * - 提示词通过 [PluginRepository.codePromptProvider] 合并进既有插件提示词入口（AgentLoop 不用改）；
 * - 工具通过 [toolDefs] / [execute] 暴露给 ToolRegistry。
 *
 * 安全：启用前由 UI 明确确认；宿主使用 [LinuxEnv.prepareCodePlugin] 的受限挂载（无 /sdcard 等）。
 */
@Singleton
class CodePluginManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val shell: ShellExecutor,
    private val pluginRepository: PluginRepository,
) {

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; isLenient = false }
    private val mutex = Mutex()
    private val state = MutableStateFlow<List<CodePluginMeta>>(emptyList())
    val plugins: StateFlow<List<CodePluginMeta>> = state.asStateFlow()

    private val busyState = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = busyState.asStateFlow()

    private val installState = MutableStateFlow(CodePluginInstallState())
    val installProgress: StateFlow<CodePluginInstallState> = installState.asStateFlow()

    private val eventState = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val events: SharedFlow<String> = eventState.asSharedFlow()

    private var process: Process? = null
    private var hostPort: Int = 0
    private var hostToken: String = ""
    private var hostGeneration: Int = 0
    private val bindings = linkedMapOf<String, Binding>()
    private val prompts = mutableListOf<PluginPromptBlock>()
    private val hostLog = StringBuilder()

    private data class Binding(
        val exposed: String,
        val hostKey: String,
        val pluginId: String,
        val description: String,
        val parameters: JsonObject,
    )

    private val rootDir: File get() = File(context.filesDir, "linux/code-plugins")
    private val hostDir: File get() = File(context.filesDir, "linux/plugin-host")
    private val stateFile: File get() = File(context.filesDir, "linux/code-plugins.json")

    init {
        runCatching { loadState() }
        pluginRepository.codePromptProvider = { prompts.toList() }
    }

    private fun loadState() {
        val text = stateFile.takeIf { it.isFile }?.readText().orEmpty()
        val list = if (text.isBlank()) emptyList() else json.decodeFromString<List<CodePluginMeta>>(text)
        state.value = list
    }

    private fun saveState() {
        runCatching {
            stateFile.parentFile?.mkdirs()
            stateFile.writeText(json.encodeToString(ListSerializer, state.value))
        }
    }

    private fun setPlugins(list: List<CodePluginMeta>) {
        state.value = list
        saveState()
    }

    /** 安装随 APK 带的示例代码插件（MVP 自测/演示用）。 */
    suspend fun installSample(): Result<Unit> = mutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                val src = "kai-code-plugins/hello"
                val dest = File(rootDir, "kai-plugin-hello")
                copyAssetDir(src, dest)
                val pkg = readPackage(dest)
                val existing = state.value.firstOrNull { it.id == pkg.first }
                val meta = CodePluginMeta(
                    id = pkg.first,
                    name = pkg.second,
                    version = pkg.third,
                    enabled = existing?.enabled ?: false,
                    source = "示例插件",
                )
                val next = state.value.filterNot { it.id == meta.id } + meta
                setPlugins(next)
            }
        }
    }

    /**
     * 从链接安装代码插件（GitHub 仓库/zip 直链）。
     *
     * 只接受 https；下载上限 25MB；zip 解压做路径穿越校验；找到含 package.json 的插件根目录后
     * 安装为**未启用**，由用户确认风险后再开。
     */
    suspend fun installFromUrl(raw: String): Result<Unit> = mutex.withLock {
        installState.value = CodePluginInstallState(busy = true, phase = "准备下载")
        try {
            withContext(Dispatchers.IO) {
                val result = runCatching {
                    val candidates = CodePluginSource.directCandidates(raw)
                    if (candidates.isEmpty()) error("只支持 https 链接")
                    val mirrors = CodePluginSource.mirrorCandidates(raw)
                    val all = candidates.map { it to false } + mirrors.map { it to true }
                    var lastError: String? = null
                    for ((url, mirror) in all) {
                        installState.value = CodePluginInstallState(
                            busy = true,
                            phase = if (mirror) "通过镜像下载" else "正在下载",
                            usingMirror = mirror,
                        )
                        val zipFile = try {
                            downloadPluginZip(url) { total ->
                                installState.value = CodePluginInstallState(
                                    busy = true,
                                    phase = if (mirror) "通过镜像下载" else "正在下载",
                                    bytes = total,
                                    usingMirror = mirror,
                                )
                            }
                        } catch (t: Throwable) {
                            lastError = t.message ?: "下载失败"
                            continue
                        }
                        try {
                            installState.value = CodePluginInstallState(busy = true, phase = "正在解压安装", usingMirror = mirror)
                            installZipLocked(zipFile, raw)
                            return@runCatching
                        } catch (t: Throwable) {
                            lastError = t.message ?: "插件包无效"
                        } finally {
                            zipFile.delete()
                        }
                    }
                    error(lastError ?: "没有找到可安装的插件包")
                }
                result.onFailure { eventState.tryEmit(it.message ?: "链接安装失败") }
                result
            }
        } finally {
            installState.value = CodePluginInstallState()
        }
    }

    private fun downloadPluginZip(url: String, onProgress: (Long) -> Unit): File {
        val target = File(context.filesDir, "linux/downloads/plugin-" + UUID.randomUUID() + ".zip")
        target.parentFile?.mkdirs()
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 45_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "KAI-Plugin-Installer")
        try {
            if (conn.responseCode !in 200..299) error("下载失败（HTTP " + conn.responseCode + "）")
            val startedAt = System.currentTimeMillis()
            var lastNotify = 0L
            conn.inputStream.use { input ->
                target.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_PLUGIN_ZIP_BYTES) error("插件包过大（上限 60MB）")
                        out.write(buf, 0, n)
                        val now = System.currentTimeMillis()
                        if (now - lastNotify > 400) {
                            lastNotify = now
                            onProgress(total)
                        }
                        // 直连太慢/卡住 → 快速失败，换镜像；避免用户等 10 分钟看到 6MB。
                        val elapsed = now - startedAt
                        if (elapsed in 20_000..180_000 && total < 350_000) {
                            error("下载过慢，尝试镜像")
                        }
                        if (elapsed in 60_000..180_000 && total < 1_200_000) {
                            error("下载过慢（仓库较大或网络较差）")
                        }
                        if (elapsed > 180_000) error("下载超时（仓库较大或网络较差）")
                    }
                    onProgress(total)
                }
            }
        } catch (t: Throwable) {
            target.delete()
            throw t
        }
        return target
    }

    private fun installZipLocked(zip: File, sourceUrl: String) {
        val temp = File(context.cacheDir, "code-plugin-" + UUID.randomUUID())
        try {
            temp.mkdirs()
            ZipFile(zip).use { zf ->
                for (entry in zf.entries()) {
                    if (entry.isDirectory) continue
                    val dest = File(temp, entry.name)
                    val prefix = temp.canonicalPath + File.separator
                    if (!dest.canonicalPath.startsWith(prefix)) error("插件包路径非法")
                    dest.parentFile?.mkdirs()
                    zf.getInputStream(entry).use { input -> dest.outputStream().use { input.copyTo(it) } }
                }
            }
            val pkgDir = findPluginRoot(temp) ?: error("插件包里没有 package.json")
            val name = readPackage(pkgDir).first
            val dest = File(rootDir, name)
            if (dest.exists()) error("插件已存在：请先删除旧插件")
            dest.parentFile?.mkdirs()
            if (!pkgDir.renameTo(dest)) {
                pkgDir.copyRecursively(dest, overwrite = true)
            }
            val meta = CodePluginMeta(id = name, name = name, version = readPackage(dest).third, enabled = false, source = sourceUrl)
            setPlugins(state.value.filterNot { it.id == name } + meta)
        } finally {
            temp.deleteRecursively()
        }
    }

    private fun findPluginRoot(dir: File): File? {
        if (File(dir, "package.json").isFile) return dir
        val children = dir.listFiles()?.filter { it.isDirectory }.orEmpty()
        if (children.size == 1) {
            val only = children.first()
            if (File(only, "package.json").isFile) return only
        }
        return dir.walkTopDown().maxDepth(3).firstOrNull { it.isDirectory && File(it, "package.json").isFile }
    }

    /** 启用/停用；会重启宿主让工具表与启用状态一致。 */
    suspend fun setEnabled(id: String, enabled: Boolean): Result<Unit> = mutex.withLock {
        val meta = state.value.firstOrNull { it.id == id }
            ?: return@withLock Result.failure(IllegalStateException("插件不存在"))
        busyState.value = true
        try {
            // 2026-11-08：停用会做阻塞式 HTTP /shutdown + 等进程退出（最坏数秒），
            // 原先在 Main 上执行会让插件页冻住（ANR 风险）；整体移到 IO。
            withContext(Dispatchers.IO) {
                setPlugins(state.value.map { if (it.id == id) it.copy(enabled = enabled, error = null) else it })
                if (enabled) {
                    startHostLocked()
                } else {
                    stopHostLocked()
                    val still = state.value.filter { it.enabled }
                    if (still.isNotEmpty()) startHostLocked()
                }
            }
            Result.success(Unit)
        } catch (t: Throwable) {
            withContext(Dispatchers.IO) { stopHostLocked() }
            setPlugins(state.value.map { if (it.id == id) it.copy(enabled = false, error = friendly(t)) else it })
            Result.failure(IllegalStateException(friendly(t)))
        } finally {
            busyState.value = false
        }
    }

    suspend fun remove(id: String): Result<Unit> = mutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                File(rootDir, id).deleteRecursively()
                setPlugins(state.value.filterNot { it.id == id })
                stopHostLocked()
                if (state.value.any { it.enabled }) startHostLocked()
            }
        }
    }

    /** 启动后第一次要用工具时调用；没有启用插件则直接返回。 */
    suspend fun ensureStarted() {
        if (plugins.value.none { it.enabled }) return
        if (process?.isAlive == true) return
        mutex.withLock {
            if (process?.isAlive == true || plugins.value.none { it.enabled }) return@withLock
            busyState.value = true
            try {
                startHostLocked()
            } catch (t: Throwable) {
                stopHostLocked()
                setPlugins(state.value.map { it.copy(error = friendly(t)) })
            } finally {
                busyState.value = false
            }
        }
    }

    /** 模型侧工具定义（只有宿主已注册的工具）。 */
    fun toolDefs(): List<LlmToolDef> = bindings.values.map {
        LlmToolDef(name = it.exposed, description = it.description, parametersJson = it.parameters)
    }

    fun hasTool(exposedName: String): Boolean = bindings.containsKey(exposedName)

    fun toolNames(): List<String> = bindings.keys.toList()

    suspend fun execute(exposedName: String, argsJson: String): ToolResult {
        val b = bindings[exposedName] ?: return ToolResult.error("插件工具已不可用（插件可能已停用）")
        val args = runCatching { json.parseToJsonElement(argsJson).jsonObject }.getOrElse {
            return ToolResult.error("参数不是合法 JSON")
        }
        val payload = buildJsonObject {
            put("tool", b.hostKey)
            put("args", args)
        }
        val r = httpPost("/tool", payload.toString(), readTimeoutMs = 65_000)
            ?: return ToolResult.error("插件宿主没有响应")
        val obj = runCatching { json.parseToJsonElement(r).jsonObject }.getOrNull()
            ?: return ToolResult.error("插件返回格式异常")
        val ok = obj["ok"]?.jsonPrimitive?.content?.toBoolean() ?: false
        return if (ok) {
            ToolResult.ok(obj["result"]?.jsonPrimitive?.content ?: "")
        } else {
            ToolResult.error("插件执行失败：" + (obj["error"]?.jsonPrimitive?.content ?: "未知错误"))
        }
    }

    /** 供 AgentTool 适配器使用（当前工具走 ToolRegistry 直连，保留给后续 UI/子代理）。 */
    fun agentTools(): List<AgentTool> = bindings.values.map { b ->
        object : AgentTool {
            override val name = b.exposed
            override val description = b.description
            override val parameters = b.parameters
            override val risk = ToolRisk.HIGH
            override suspend fun execute(args: JsonObject): ToolResult =
                execute(b.exposed, args.toString())
        }
    }

    // ---------- 宿主生命周期 ----------

    private suspend fun startHostLocked() = withContext(Dispatchers.IO) {
        stopHostLocked()
        val enabled = state.value.filter { it.enabled }
        if (enabled.isEmpty()) return@withContext
        val nodeError = ensureNode()
        if (nodeError != null) error(nodeError)
        copyHostAsset()
        hostPort = ServerSocket(0).use { it.localPort }
        hostToken = UUID.randomUUID().toString().replace("-", "")
        hostLog.setLength(0)
        val only = enabled.joinToString(",") { it.id }
        val command = "node22 /kai/linux/plugin-host/host.mjs --dir /kai/linux/code-plugins " +
            "--only '$only' --port $hostPort --token '$hostToken'"
        val launch = LinuxEnv.prepareCodePlugin(context, command)
        val pb = ProcessBuilder(launch.argv).redirectErrorStream(true)
        pb.environment().putAll(launch.env)
        val p = pb.start()
        process = p
        hostGeneration++
        val gen = hostGeneration
        Thread({
            // 2026-11-08 真机崩溃修复（P0）：停用/重启插件时 stopHostLocked() 会从**另一个线程**
            // destroy 进程并关闭流，这里 readLine 会抛 InterruptedIOException；旧实现没有 catch，
            // 后台线程未捕获异常 → 整个 App 进程 FATAL EXCEPTION（真机 3 次崩溃日志即此堆栈）。
            // 读线程只负责转发日志，任何异常都只能自行吞掉并退出，绝不允许杀死进程。
            try {
                p.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (gen == hostGeneration) {
                            Log.i(TAG, line.take(500))
                            synchronized(hostLog) {
                                hostLog.append(line.take(300)).append("\n")
                                if (hostLog.length > 4000) hostLog.delete(0, hostLog.length - 4000)
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t !is InterruptedException && t !is java.io.InterruptedIOException) {
                    runCatching { Log.w(TAG, "code-plugin host reader stopped: " + t.message) }
                }
            }
        }, "kai-code-plugin-host").apply { isDaemon = true }.start()

        val deadline = System.currentTimeMillis() + 40_000
        var health: HostHealth? = null
        while (System.currentTimeMillis() < deadline) {
            if (!p.isAlive) break
            val body = httpGet("/health", 800)
            if (body != null) {
                health = runCatching { json.decodeFromString<HostHealth>(body) }.getOrNull()
                if (health?.ok == true) break
            }
            Thread.sleep(400)
        }
        if (health?.ok != true) {
            p.destroyForcibly()
            process = null
            error("插件宿主启动失败" + hostLogTail())
        }
        applyHealth(health!!)
    }

    private suspend fun stopHostLocked() {
        if (hostPort > 0 && process?.isAlive == true) {
            runCatching { httpPost("/shutdown", "{}", readTimeoutMs = 1_000) }
        }
        hostGeneration++
        process?.let {
            runCatching { it.destroy() }
            runCatching { it.waitFor(3, java.util.concurrent.TimeUnit.SECONDS) }
            runCatching { if (it.isAlive) it.destroyForcibly() }
        }
        process = null
        hostPort = 0
        hostToken = ""
        // 兜底：proot 主进程被强杀时 guest 里的 node 可能残留（--kill-on-exit 来不及），
        // 再在 guest 里按命令行精确清一次；只匹配本插件宿主，不影响其它进程。
        runCatching { shell.execLinux("pkill -f 'kai-plugin-host/host.mjs' >/dev/null 2>&1 || true", 15_000) }
        bindings.clear()
        prompts.clear()
    }

    private fun applyHealth(health: HostHealth) {
        if (health.apiVersion != 1) error("插件运行环境版本不兼容（apiVersion=${health.apiVersion}）")
        val enabledIds = state.value.filter { it.enabled }.map { it.id }.toSet()
        val byId = health.plugins.associateBy { it.id }
        bindings.clear()
        prompts.clear()
        val newState = state.value.map { meta ->
            if (!meta.enabled) return@map meta.copy(tools = emptyList(), prompt = "", error = null)
            val hp = byId[meta.id]
            if (hp == null) {
                meta.copy(tools = emptyList(), prompt = "", error = "插件没有成功加载，请检查插件代码")
            } else {
                hp.tools.forEach { t ->
                    val exposed = CodePluginNames.exposedName(meta.id, t.name)
                    if (!bindings.containsKey(exposed)) {
                        bindings[exposed] = Binding(exposed, meta.id + ":" + t.name, meta.id, t.description, t.parameters)
                    }
                }
                if (hp.prompt.isNotBlank()) {
                    prompts += PluginPromptBlock(
                        name = "code:" + meta.name,
                        prompt = hp.prompt,
                        skillRefs = emptyList(),
                        mcpPresets = emptyList(),
                        builtin = false,
                    )
                }
                meta.copy(name = hp.name.ifBlank { meta.name }, tools = hp.tools.map { it.name }, prompt = hp.prompt, error = null)
            }
        }
        // 宿主里多出来的插件（不在启用列表）不暴露，避免目录被扫到就执行。
        setPlugins(newState.filter { enabledIds.contains(it.id) || !it.enabled })
    }

    /**
     * 插件宿主固定用 Node 22：Ubuntu 24.04 自带的 Node 18 在 PRoot 下 ESM loader 打不开 .mjs，
     * Node 22 实测正常。首次启用时下载官方 arm64 包并校验 SHA-256，解压到 rootfs。
     */
    private suspend fun ensureNode(): String? = withContext(Dispatchers.IO) {
        if (!LinuxEnv.isReady(context)) {
            return@withContext "内置 Linux 环境还没装：请到「设置 → Linux 终端环境」下载安装后再启用代码插件。"
        }
        val check = runCatching { shell.execLinux("command -v node22", 20_000) }.getOrNull()
        if (check?.ok == true) return@withContext null
        val downloaded = downloadNode22()
        if (downloaded != null) return@withContext downloaded
        val extract = runCatching {
            shell.execLinux(
                "mkdir -p /opt/kai-node && tar -xzf /kai/linux/node22.tar.gz -C /opt/kai-node --strip-components=1 && " +
                    "ln -sf /opt/kai-node/bin/node /usr/local/bin/node22 && node22 --version",
                300_000,
            )
        }.getOrNull()
        Log.i(TAG, "node22 extract exit=${extract?.exitCode} err=${extract?.stderr?.takeLast(300)}")
        if (extract?.ok == true) return@withContext null
        val detail = (extract?.stderr ?: "").lineSequence().firstOrNull { it.isNotBlank() }?.take(140)
        "准备插件运行环境失败" + (detail?.let { "（" + it + "）" } ?: "")
    }

    /** 下载 Node 22 arm64 包到 App 私有目录；返回 null=成功，非 null=错误文案。 */
    private fun downloadNode22(): String? {
        val target = File(context.filesDir, "linux/node22.tar.gz")
        if (target.isFile && target.length() in 1..MAX_NODE_BYTES) {
            return if (sha256(target) == NODE22_SHA256) null else target.delete().let { "下载的 Node 包校验失败" }
        }
        return runCatching {
            target.parentFile?.mkdirs()
            val conn = URL(NODE22_URL).openConnection() as HttpURLConnection
            conn.connectTimeout = 20_000
            conn.readTimeout = 120_000
            conn.instanceFollowRedirects = true
            conn.inputStream.use { input ->
                target.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_NODE_BYTES) error("Node 包过大")
                        out.write(buf, 0, n)
                    }
                }
            }
            if (sha256(target) != NODE22_SHA256) {
                target.delete()
                "下载的 Node 包校验失败，请检查网络后重试"
            } else null
        }.getOrElse {
            target.delete()
            "下载插件运行环境失败：请检查网络后重试"
        }
    }

    private fun sha256(file: File): String = java.security.MessageDigest.getInstance("SHA-256").let { md ->
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun copyHostAsset() {
        hostDir.mkdirs()
        context.assets.open("kai-plugin-host/host.mjs").use { input ->
            File(hostDir, "host.mjs").outputStream().use { input.copyTo(it) }
        }
    }

    private fun copyAssetDir(assetPath: String, dest: File) {
        val children = context.assets.list(assetPath).orEmpty()
        if (children.isEmpty()) {
            dest.parentFile?.mkdirs()
            context.assets.open(assetPath).use { input -> dest.outputStream().use { input.copyTo(it) } }
            return
        }
        dest.mkdirs()
        children.forEach { child -> copyAssetDir(assetPath + "/" + child, File(dest, child)) }
    }

    /** 读 package.json 的 name/version（只用于展示与目录标识；执行前宿主还会再校验）。 */
    private fun readPackage(dir: File): Triple<String, String, String> {
        val pkgFile = File(dir, "package.json")
        val obj = json.parseToJsonElement(pkgFile.readText()).jsonObject
        val name = obj["name"]?.jsonPrimitive?.content?.trim().orEmpty()
        val version = obj["version"]?.jsonPrimitive?.content?.trim().orEmpty().ifBlank { "1.0.0" }
        if (!CODE_ID.matches(name)) error("插件包名非法")
        return Triple(name, name, version)
    }

    // ---------- 本机 HTTP ----------

    private fun httpGet(path: String, readTimeoutMs: Int): String? = runCatching {
        val conn = URL("http://127.0.0.1:$hostPort$path").openConnection() as HttpURLConnection
        conn.connectTimeout = 800
        conn.readTimeout = readTimeoutMs
        conn.setRequestProperty("X-KAI-Plugin-Host-Token", hostToken)
        conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
    }.getOrNull()

    private fun httpPost(path: String, body: String, readTimeoutMs: Int): String? = runCatching {
        val conn = URL("http://127.0.0.1:$hostPort$path").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 1_500
        conn.readTimeout = readTimeoutMs
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.setRequestProperty("X-KAI-Plugin-Host-Token", hostToken)
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        stream?.use { it.readBytes().toString(Charsets.UTF_8) }
    }.getOrNull()

    private fun hostLogTail(): String {
        val text = synchronized(hostLog) { hostLog.toString().trim() }
        if (text.isBlank()) return "（宿主没有输出）"
        return "：" + text.lineSequence().filter { it.isNotBlank() }.toList().takeLast(2).joinToString(" | ").take(240)
    }

    private fun friendly(t: Throwable): String = when {
        t.message?.contains("Linux") == true -> t.message!!
        t.message?.contains("Node") == true -> t.message!!
        else -> "插件运行失败：" + (t.message ?: "未知错误")
    }

    private companion object {
        const val TAG = "KAI_CODE_PLUGIN"
        const val NODE22_URL = "https://nodejs.org/dist/v22.14.0/node-v22.14.0-linux-arm64.tar.gz"
        const val NODE22_SHA256 = "8cf30ff7250f9463b53c18f89c6c606dfda70378215b2c905d0a9a8b08bd45e0"
        const val MAX_NODE_BYTES = 120L * 1024 * 1024
        const val MAX_PLUGIN_ZIP_BYTES = 60L * 1024 * 1024
        val CODE_ID = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
        val ListSerializer = kotlinx.serialization.builtins.ListSerializer(CodePluginMeta.serializer())
    }
}

/** 插件工具名映射（纯函数，便于单测）：插件 id/工具名 → 模型可见的唯一工具名。 */
object CodePluginNames {

    fun exposedName(pluginId: String, toolName: String): String {
        fun clean(s: String): String = s.lowercase()
            .replace(Regex("[^a-z0-9_]"), "_")
            .trim('_')
            .ifBlank { "x" }
        var name = "plugin_" + clean(pluginId) + "_" + clean(toolName)
        if (name.length > 64) name = name.take(64).trimEnd('_')
        if (!name.first().isLetter()) name = "p_" + name
        return name
    }
}


/** 代码插件链接来源解析（纯函数，便于单测）。 */
object CodePluginSource {

    private val githubRepo = Regex("^https://github\\.com/([^/]+)/([^/]+?)(?:\\.git)?/?$")

    /** 直连下载地址；GitHub 仓库优先 main，找不到再试 master。 */
    fun directCandidates(raw: String): List<String> = zipCandidates(raw)

    /** 镜像候选（仅在直连过慢/失败时尝试；第三方镜像，界面会提示）。 */
    fun mirrorCandidates(raw: String): List<String> {
        val url = raw.trim()
        val m = githubRepo.matchEntire(url) ?: return emptyList()
        val owner = m.groupValues[1]
        val repo = m.groupValues[2]
        val archive = "https://github.com/" + owner + "/" + repo + "/archive/refs/heads/"
        val out = mutableListOf<String>()
        for (mirror in listOf("https://ghproxy.net/", "https://gh-proxy.com/")) {
            for (branch in listOf("main", "master")) out += mirror + archive + branch + ".zip"
        }
        return out
    }

    /** 支持的下载地址；GitHub 仓库优先 main，找不到再试 master。 */
    fun zipCandidates(raw: String): List<String> {
        val url = raw.trim()
        if (!url.startsWith("https://")) return emptyList()
        val m = githubRepo.matchEntire(url)
        if (m != null) {
            val owner = m.groupValues[1]
            val repo = m.groupValues[2]
            return listOf(
                "https://codeload.github.com/" + owner + "/" + repo + "/zip/refs/heads/main",
                "https://codeload.github.com/" + owner + "/" + repo + "/zip/refs/heads/master",
            )
        }
        return if (url.endsWith(".zip")) listOf(url) else emptyList()
    }
}
