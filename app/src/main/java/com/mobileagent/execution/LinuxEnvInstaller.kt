package com.mobileagent.execution

import android.content.Context
import android.os.StatFs
import com.mobileagent.util.TarGzExtractor
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 内置 Linux 环境（Ubuntu + PRoot）的**下载 / 校验 / 解压 / 配置**安装器。
 *
 * 设计约束（用户明确要求 + 项目纪律）：
 * - **不进安装包**：APK 只有几百 KB 的代码，环境在引导页/设置页按需下载；
 * - **必须下载成功**：引导流程把它做成必装步骤（没有它不能开始用）；
 * - **双源自动切换**：官方源与镜像逐字节一致，一个失败自动换另一个（弱网/墙都要能装上）；
 * - **下载后强校验 SHA256**：不匹配视为损坏/被篡改，丢弃重试（供应链防线）；
 * - 全程不需要 root / 无障碍：proot 以 App 自己的 uid 运行（guest 内 -0 是用户名层面的模拟）。
 */
@Singleton
class LinuxEnvInstaller @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    sealed interface State {
        data object NotInstalled : State

        data class Downloading(
            val label: String,
            val received: Long,
            val total: Long,
            val source: String,
        ) : State

        data object Extracting : State

        /** 首次安装后补装常用工具（Python）——避免用户第一个 Python 任务就卡在 not found。 */
        data object Preparing : State

        data object Ready : State

        data class Failed(val message: String) : State
    }

    private val _state = MutableStateFlow<State>(
        if (LinuxEnv.isReady(context)) State.Ready else State.NotInstalled,
    )
    val state: StateFlow<State> = _state

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.MINUTES)
            .build()
    }

    /** 重新读盘判断状态（安装/删除之后、以及界面进入时调用）。 */
    fun refresh() {
        if (job?.isActive == true) return
        _state.value = if (LinuxEnv.isReady(context)) State.Ready else State.NotInstalled
    }

    fun install() {
        if (job?.isActive == true) return
        job = scope.launch {
            val dlDir = File(context.filesDir, "linux-dl")
            try {
                dlDir.mkdirs()
                // 空间预检：解压后 rootfs 约 100MB，留 400MB 余量（不足时提前失败并说清原因）
                val available = runCatching {
                    StatFs(context.filesDir.absolutePath).availableBytes
                }.getOrDefault(Long.MAX_VALUE)
                if (available < 400L * 1024 * 1024) {
                    throw IOException("存储空间不足（至少再留 400MB，当前可用 ${available / 1024 / 1024}MB）")
                }
                val abi = LinuxEnv.nativeAbiAt(File(context.applicationInfo.nativeLibraryDir))
                    ?: throw IOException("当前安装包没有适用于这台设备的 Linux 运行组件，请安装支持该 CPU 的版本")
                val artifact = LinuxEnvSources.rootfsForAbi(abi.androidName)
                    ?: throw IOException("当前设备架构（${abi.androidName}）尚不支持 Linux 终端环境")
                for (artifact in listOf(artifact)) {
                    val file = File(dlDir, artifact.id + ".tar.gz")
                    download(artifact, file)
                    verify(artifact, file)
                    _state.value = State.Extracting
                    extract(artifact, file)
                    file.delete()
                }
                postConfigure(abi)
                if (!LinuxEnv.isReady(context)) {
                    throw IOException("安装校验未通过（关键文件缺失，请重试）")
                }
                // 旧版本曾在 files/linux/bin 放 proot（Android 10+ 无法执行，已改为随包 native 库）：
                // 清理遗留文件，别在用户手机上留没用的可执行残留
                runCatching { File(LinuxEnv.dir(context.filesDir), "bin").deleteRecursively() }
                runCatching { File(LinuxEnv.dir(context.filesDir), "libexec").deleteRecursively() }
                // 首次安装顺带补好 Python（≈30~60s，失败不阻塞；后续首次 Linux 命令还会重试）。
                _state.value = State.Preparing
                ensurePython3()
                _state.value = State.Ready
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.value = State.Failed(t.message ?: "安装失败，请重试")
            } finally {
                runCatching { dlDir.deleteRecursively() }
                runCatching { File(LinuxEnv.dir(context.filesDir), "rootfs.staging").deleteRecursively() }
            }
        }
    }

    /** 删除整套环境（释放空间）。安装中调用则先取消。 */
    fun remove() {
        job?.cancel()
        job = null
        scope.launch {
            runCatching { LinuxEnv.dir(context.filesDir).deleteRecursively() }
            runCatching { File(context.filesDir, "linux-dl").deleteRecursively() }
            _state.value = State.NotInstalled
        }
    }

    /**
     * 补装 Python（best-effort）：用与正式命令相同的 proot 启动方式跑一次 `true`，
     * 由 [LinuxEnv.withPythonBootstrap] 里的前置脚本完成"没有就 apt 装"。
     * 失败只记日志，不影响环境就绪（后续第一次 Linux 命令还会重试）。
     */
    private suspend fun ensurePython3() = withContext(Dispatchers.IO) {
        runCatching {
            val launch = LinuxEnv.prepare(context, "true")
            val pb = ProcessBuilder(launch.argv).redirectErrorStream(true)
            pb.environment().putAll(launch.env)
            val p = pb.start()
            val finished = p.waitFor(240, TimeUnit.SECONDS)
            if (!finished) p.destroyForcibly()
        }
    }

    // ---------- 下载 ----------

    private suspend fun download(artifact: LinuxEnvSources.Artifact, target: File) {
        var lastError = "未知错误"
        for (url in artifact.urls) {
            if (!LinuxEnvSources.urlAllowed(url)) {
                lastError = "下载地址不在白名单（已拒绝）"
                continue
            }
            for (attempt in 1..2) {
                try {
                    performDownload(artifact, url, target)
                    return
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    lastError = t.message ?: t.javaClass.simpleName
                    runCatching { target.delete() }
                }
            }
        }
        throw IOException("下载失败：$lastError（可点「重试」，或换一个网络环境再试）")
    }

    private fun performDownload(artifact: LinuxEnvSources.Artifact, url: String, target: File) {
        val request = Request.Builder().url(url).get().build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val body = response.body ?: throw IOException("响应为空")
            val total = body.contentLength().takeIf { it > 0 } ?: artifact.sizeBytes
            body.byteStream().use { input ->
                FileOutputStream(target).use { output ->
                    val buf = ByteArray(64 * 1024)
                    var received = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        received += n
                        _state.value = State.Downloading(
                            label = artifact.label,
                            received = received,
                            total = total,
                            source = LinuxEnvSources.hostOf(url),
                        )
                    }
                }
            }
        }
        if (target.length() <= 0) throw IOException("下载内容为空")
    }

    private fun verify(artifact: LinuxEnvSources.Artifact, file: File) {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(artifact.sha256, ignoreCase = true)) {
            file.delete()
            throw IOException("${artifact.label} 校验失败（文件损坏或被篡改），请重试")
        }
    }

    // ---------- 解压与配置 ----------

    private fun extract(artifact: LinuxEnvSources.Artifact, file: File) {
        // rootfs 先解到 staging，再整体改名替换 —— 中途失败不会留下半死的 rootfs
        val linuxDir = LinuxEnv.dir(context.filesDir)
        val staging = File(linuxDir, "rootfs.staging")
        staging.deleteRecursively()
        staging.mkdirs()
        file.inputStream().use { TarGzExtractor.extract(it, staging, artifact.stripComponents) }
        val real = LinuxEnv.rootfsDir(context.filesDir)
        real.deleteRecursively()
        if (!staging.renameTo(real)) throw IOException("rootfs 安装失败（重命名被拒绝）")
    }

    private fun postConfigure(abi: LinuxEnv.Abi) {
        val rootfs = LinuxEnv.rootfsDir(context.filesDir)
        runCatching {
            File(rootfs, "etc/resolv.conf").writeText(LinuxEnv.RESOLV_CONF)
        }
        runCatching {
            File(rootfs, "etc/apt/sources.list.d/ubuntu.sources").writeText(LinuxEnv.aptSourcesFor(abi))
        }
        runCatching {
            File(rootfs, "etc/apt/apt.conf.d/99kai").writeText("Acquire::Retries \"3\";\n")
        }
    }
}
