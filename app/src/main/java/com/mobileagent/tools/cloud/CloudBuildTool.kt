package com.mobileagent.tools.cloud

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Base64
import androidx.core.content.FileProvider
import com.mobileagent.data.remote.KaiAccountClient
import com.mobileagent.data.repo.KaiAccountRepository
import com.mobileagent.data.repo.KaiHome
import com.mobileagent.tools.QuestionGate
import com.mobileagent.tools.RunContextHolder
import com.mobileagent.tools.StreamedAgentTool
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.ToolRisk
import com.mobileagent.tools.WorkspaceHolder
import com.mobileagent.tools.bool
import com.mobileagent.tools.prop
import com.mobileagent.tools.schemaObject
import com.mobileagent.tools.str
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * 云端编译工具（P0，2026-11-09）：手机上的 Android 项目 → 云端编译环境 → 回传 APK。
 *
 * 链路：客户端 → PocketBase 网关（账号鉴权 + 会员门禁）→ 服务端编译容器。
 * 上传/下载都走分片；编译结束后云端删除源码（服务端负责），本地只保留回传的 APK。
 *
 * 设计约束：
 * - 只在用户明确要求"云端环境/手机编不了"时使用；不自动替用户上传项目；
 * - 上传前在工具输出里说明"会上传到云端"，用户能看到；
 * - 会员门禁在服务端硬校验（本工具只做友好提示，改包也拿不到算力）；
 * - 安装 APK 走系统安装器（用户还要在系统界面确认一次），不静默安装。
 */
@Singleton
class CloudBuildTool @Inject constructor(
    @ApplicationContext private val context: Context,
    private val account: KaiAccountRepository,
    /** 云端任务长时间无进展时，用提问卡片让用户选「继续等待 / 取消任务」。 */
    private val questions: QuestionGate,
    http: OkHttpClient,
) : StreamedAgentTool {

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    private val client = http.newBuilder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .build()

    override val name: String = "cloud_build"

    override val description: String =
        "把手机上的 Android 项目上传到云端环境构建，返回可安装的 APK。只在用户明确要求云端构建、" +
            "或本机确实缺少所需的编译环境/工具时使用。path 是项目目录（含 settings.gradle 或 settings.gradle.kts）。" +
            "会上传项目源码到云端，编译完成后云端立即删除源码。会员功能。"

    override val parameters: JsonObject = schemaObject(
        properties = mapOf(
            "path" to prop("string", "项目目录：绝对路径，或相对当前工作区的路径"),
            "install" to prop("boolean", "编译成功后是否拉起系统安装器（默认 true）"),
        ),
        required = listOf("path"),
    )

    override val risk: ToolRisk = ToolRisk.MEDIUM
    override val timeoutMs: Long = 30 * 60 * 1000L
    override val concurrencySafe: Boolean = false

    override suspend fun execute(args: JsonObject): ToolResult = executeWithStream(args) {}

    override suspend fun executeWithStream(
        args: JsonObject,
        onOutput: suspend (String) -> Unit,
    ): ToolResult = withContext(Dispatchers.IO) {
        val rawPath = args.str("path")?.trim().orEmpty()
        if (rawPath.isBlank()) {
            return@withContext ToolResult.error("缺少 path：请传项目目录（含 settings.gradle 或 settings.gradle.kts）")
        }
        val projectDir = resolveProjectDir(rawPath)
            ?: return@withContext ToolResult.error("找不到项目目录：$rawPath（需要包含 settings.gradle 或 settings.gradle.kts）")
        val install = args.bool("install") ?: true

        val token = account.authTokenOrNull()
            ?: return@withContext ToolResult.error("请先登录 KAI 账号后再使用云端环境")
        var jobId: String? = null
        var tempZip: File? = null
        try {
            onOutput("检查云端环境权限…\n")
            val config = fetchConfig(token)
            if (!config.allowed) {
                return@withContext ToolResult.error(
                    if (config.plan == "free") "云端环境是会员功能，请先开通会员后再试" else "当前账号暂无云端编译权限",
                )
            }
            val maxZipBytes = (config.maxZipMb.coerceIn(1, 800)) * 1024L * 1024L
            val chunkBytes = (config.chunkKb.coerceIn(64, 384)) * 1024

            onOutput("打包项目：${projectDir.absolutePath}\n")
            val packed = packProject(projectDir, maxZipBytes)
                ?: return@withContext ToolResult.error("项目为空或超过云端大小限制（${config.maxZipMb}MB）")
            tempZip = packed.file
            onOutput("压缩完成：${fmtSize(packed.file.length())}，开始上传（编译结束云端会删除源码）\n")

            val localJobId = createJob(token, tempZip.length())
            jobId = localJobId
            uploadProject(token, localJobId, tempZip, chunkBytes, onOutput)
            finishUpload(token, localJobId)
            val status = waitForBuild(token, localJobId, onOutput)
                ?: return@withContext ToolResult.error("云端环境执行失败或超时，请稍后重试")

            val apkBytes = downloadApk(token, localJobId, status.apkSize, onOutput)
            val sha = sha256(apkBytes)
            if (!status.apkSha256.isNullOrBlank() && !sha.equals(status.apkSha256, ignoreCase = true)) {
                return@withContext ToolResult.error("APK 下载校验失败（sha256 不一致），已丢弃，请重试")
            }
            val saved = saveApk(localJobId, status.apkName, apkBytes)
            val installNote = if (install) launchInstaller(saved) else "未自动拉起安装器，可手动安装：${saved.absolutePath}"
            onOutput("[cloud-progress] stage=done\n")
            ToolResult.ok(
                buildString {
                    append("云端环境构建成功。\n")
                    append("APK：${saved.absolutePath}\n")
                    append("大小：${fmtSize(apkBytes.size.toLong())}\n")
                    append("sha256：$sha\n")
                    append("编译耗时：${status.durationMs / 1000} 秒\n")
                    if (installNote.isNotBlank()) append(installNote)
                },
            )
        } catch (t: Throwable) {
            if (t is CloudCanceledException) {
                cancelCloudJob(token, jobId)
                return@withContext ToolResult.ok("已取消云端任务（用户选择取消等待），云端已停止且不会继续消耗资源。")
            }
            if (t is kotlinx.coroutines.CancellationException) {
                cancelCloudJob(token, jobId)
                throw t
            }
            ToolResult.error("云端环境执行失败：${friendlyError(t)}")
        } finally {
            runCatching { tempZip?.delete() }
        }
    }

    /**
     * 原生编译（C/C++/NDK/SO）：上传源码目录 → 云端 clang 编 aarch64 可执行/so → 回传文件。
     * 不执行任意命令；只使用服务端固定参数。
     */
    internal suspend fun runNativeBuild(
        rawPath: String,
        mode: String,
        outputName: String?,
        onOutput: suspend (String) -> Unit,
    ): ToolResult = withContext(Dispatchers.IO) {
        if (mode != "exe" && mode != "shared") {
            return@withContext ToolResult.error("mode 只能是 exe（可执行文件）或 shared（.so）")
        }
        val projectDir = resolveNativeDir(rawPath)
            ?: return@withContext ToolResult.error("找不到源码目录：$rawPath")
        val token = account.authTokenOrNull()
            ?: return@withContext ToolResult.error("请先登录 KAI 账号后再使用云端环境")
        var jobId: String? = null
        var tempZip: File? = null
        try {
            onOutput("检查云端环境权限…\n")
            val config = fetchConfig(token)
            if (!config.allowed) {
                return@withContext ToolResult.error(
                    if (config.plan == "free") "云端环境是会员功能，请先开通会员后再试" else "当前账号暂无云端编译权限",
                )
            }
            val maxZipBytes = (config.maxZipMb.coerceIn(1, 800)) * 1024L * 1024L
            val chunkBytes = (config.chunkKb.coerceIn(64, 384)) * 1024
            onOutput("打包源码：${projectDir.absolutePath}\n")
            val packedNative = packProject(projectDir, maxZipBytes, requireAndroid = false)
                ?: return@withContext ToolResult.error("源码为空或超过云端大小限制（${config.maxZipMb}MB）")
            tempZip = packedNative.file
            onOutput("压缩完成：${fmtSize(packedNative.file.length())}，开始上传（完成后云端删除源码）\n")
            val localJobId = createJob(
                token, tempZip.length(), capability = "native_build",
                nativeMode = mode, nativeOutput = outputName,
            )
            jobId = localJobId
            uploadProject(token, localJobId, tempZip, chunkBytes, onOutput)
            finishUpload(token, localJobId)
            val status = waitForBuild(token, localJobId, onOutput)
                ?: return@withContext ToolResult.error("云端原生编译失败或超时")
            val total = status.artifactSize
            if (total <= 0) return@withContext ToolResult.error("云端没有返回编译产物")
            val bytes = downloadArtifact(token, localJobId, total, onOutput)
            val sha = sha256(bytes)
            if (!status.artifactSha256.isNullOrBlank() && !sha.equals(status.artifactSha256, ignoreCase = true)) {
                return@withContext ToolResult.error("产物下载校验失败（sha256 不一致），已丢弃，请重试")
            }
            val saved = saveArtifact(localJobId, status.artifactName, bytes)
            onOutput("[cloud-progress] stage=done\n")
            ToolResult.ok(
                buildString {
                    append("云端原生编译成功。\n")
                    append("产物：${saved.absolutePath}\n")
                    append("类型：${if (mode == "exe") "aarch64 可执行文件" else "aarch64 共享库 (.so)"}\n")
                    append("大小：${fmtSize(bytes.size.toLong())}\n")
                    append("sha256：$sha\n")
                    append("编译耗时：${status.durationMs / 1000} 秒\n")
                    append("说明：产物是 Android aarch64 架构，可在手机/ARM64 环境使用；云端源码已删除。\n")
                    append("注意：Android 系统通常不允许直接运行 App 数据目录里的可执行文件；如需运行，请复制到 root 可执行目录再用 root 执行，不要反复尝试直接运行。")
                },
            )
        } catch (t: Throwable) {
            if (t is CloudCanceledException) {
                cancelCloudJob(token, jobId)
                return@withContext ToolResult.ok("已取消云端任务（用户选择取消等待），云端已停止且不会继续消耗资源。")
            }
            if (t is kotlinx.coroutines.CancellationException) {
                cancelCloudJob(token, jobId)
                throw t
            }
            ToolResult.error("云端原生编译失败：${friendlyError(t)}")
        } finally {
            runCatching { tempZip?.delete() }
        }
    }

    /**
     * 通用云端任务：能力 id 来自 cloud_env 清单；客户端只负责上传/排队/进度/下载/确认删除。
     * 具体工具链由服务端能力适配器决定，不接受任意命令。
     */
    internal suspend fun runCloudTask(
        capability: String,
        rawPath: String,
        install: Boolean,
        mode: String,
        outputName: String?,
        extraOptions: JsonObject?,
        onOutput: suspend (String) -> Unit,
    ): ToolResult = withContext(Dispatchers.IO) {
        val projectDir = resolveNativeDir(rawPath)
            ?: return@withContext ToolResult.error("找不到目录：$rawPath")
        val token = account.authTokenOrNull()
            ?: return@withContext ToolResult.error("请先登录 KAI 账号后再使用云端环境")
        var jobId: String? = null
        var tempZip: File? = null
        try {
            onOutput("检查云端环境权限…\n")
            val config = fetchConfig(token)
            if (!config.allowed) {
                return@withContext ToolResult.error(
                    if (config.plan == "free") "云端环境是会员功能，请先开通会员后再试" else "当前账号暂无云端编译权限",
                )
            }
            val desc = config.capabilities.firstOrNull { it.id == capability }
                ?: return@withContext ToolResult.error("云端没有能力：$capability（先调用 cloud_env 查询可用能力）")
            val maxZipBytes = (config.maxZipMb.coerceIn(1, 800)) * 1024L * 1024L
            val chunkBytes = (config.chunkKb.coerceIn(64, 384)) * 1024
            val requireAndroid = desc.inputKind == "android_project"
            val analysisInput = desc.inputKind == "apk_input" || desc.inputKind == "native_input"
            onOutput("打包：${projectDir.absolutePath}\n")
            val packed = packProject(
                projectDir,
                maxZipBytes,
                requireAndroid = requireAndroid,
                includeApk = analysisInput,
            )
                ?: return@withContext ToolResult.error(
                    when {
                        analysisInput -> "没有找到可分析的文件（APK/SO）或超过大小限制（${config.maxZipMb}MB）"
                        requireAndroid -> "不是有效 Android 工程或超过大小限制（${config.maxZipMb}MB）"
                        else -> "源码为空或超过大小限制（${config.maxZipMb}MB）"
                    },
                )
            tempZip = packed.file
            // 2026-11-20：上传前按服务端下发的单文件上限预判，别让几百 MB 的样本白传一遍
            val reject = cloudInputRejectReason(capability, desc.name, desc.maxInputMb, packed.stats)
            if (reject != null) {
                onOutput(reject + "\n")
                return@withContext ToolResult.error(reject)
            }
            cloudInputLargeNotice(desc.name, desc.maxInputMb, packed.stats)?.let { onOutput(it + "\n") }
            onOutput("压缩完成：${fmtSize(packed.file.length())}，开始上传（完成后云端删除源码）\n")
            val opts = buildJsonObject {
                extraOptions?.forEach { (k, v) -> put(k, v) }
                if (capability == "native_build") {
                    put("mode", mode)
                    if (!outputName.isNullOrBlank()) put("output_name", outputName)
                }
            }
            val localJobId = createJob(
                token, tempZip.length(), capability = capability, options = opts,
            )
            jobId = localJobId
            uploadProject(token, localJobId, tempZip, chunkBytes, onOutput)
            finishUpload(token, localJobId)
            val status = waitForBuild(
                token, localJobId, onOutput, maxWaitMs = capabilityWaitMs(desc),
            )
                ?: return@withContext ToolResult.error("云端任务失败或超时")
            val total = status.artifactSize
            if (total <= 0) return@withContext ToolResult.error("云端没有返回产物")
            val bytes = downloadArtifact(token, localJobId, total, onOutput)
            val sha = sha256(bytes)
            if (!status.artifactSha256.isNullOrBlank() && !sha.equals(status.artifactSha256, ignoreCase = true)) {
                return@withContext ToolResult.error("产物下载校验失败（sha256 不一致），已丢弃，请重试")
            }
            val saved = saveArtifact(localJobId, status.artifactName, bytes)
            ackCloudJob(token, localJobId)
            onOutput("[cloud-progress] stage=done\n")
            val isApk = desc.outputKind == "apk" || status.artifactKind == "apk"
            val isZip = saved.name.endsWith(".zip", ignoreCase = true)
            ToolResult.ok(
                buildString {
                    append(if (isApk) "云端应用编译成功。\n" else "云端任务完成。\n")
                    append("能力：${desc.name}（$capability）\n")
                    append("产物：${saved.absolutePath}\n")
                    append("大小：${fmtSize(bytes.size.toLong())}\n")
                    append("sha256：$sha\n")
                    append("耗时：${status.durationMs / 1000} 秒\n")
                    append("云端源码与成品已开始清理。")
                    if (isApk) {
                        append("\n")
                        append(if (install) launchInstaller(saved) else "未自动拉起安装器，可手动安装：${saved.absolutePath}")
                    } else if (isZip) {
                        append("\n分析报告已打包成 zip（report/ 内是文本报告）。需要细看时先解压，再用 read_file 读报告或反编译产物。")
                    } else if (mode == "exe" || !saved.name.endsWith(".so")) {
                        append("\n注意：Android 系统通常不允许直接运行 App 数据目录里的可执行文件；如需运行请复制到 root 可执行目录，不要反复直接运行。")
                    }
                },
            )
        } catch (t: Throwable) {
            if (t is CloudCanceledException) {
                cancelCloudJob(token, jobId)
                return@withContext ToolResult.ok("已取消云端任务（用户选择取消等待），云端已停止且不会继续消耗资源。")
            }
            if (t is kotlinx.coroutines.CancellationException) {
                cancelCloudJob(token, jobId)
                throw t
            }
            ToolResult.error("云端任务失败：${friendlyError(t)}")
        } finally {
            runCatching { tempZip?.delete() }
        }
    }

    private suspend fun ackCloudJob(token: String, jobId: String) {
        withContext(NonCancellable) {
            runCatching { call("POST", "/api/kai/cloud/jobs/$jobId/ack", token) }
        }
    }

    private fun resolveNativeDir(raw: String): File? {
        // 相对路径有两个合理基准：会话工作区（用户指定）与会话家目录（shell 默认 cwd）。
        // 2026-11-10 真机：模型把项目建在 KAI/sessions/<id>/xxx，却传相对路径 "xxx"，
        // 只按 workspace 解析会「找不到目录」，逼模型再绕一步。两个基准都试。
        val candidates = buildList {
            if (raw.startsWith("/")) {
                add(File(raw))
            } else {
                WorkspaceHolder.workspace?.takeIf { it.isNotBlank() }?.let { add(File(it, raw)) }
                add(File(KaiHome.sessionPath(context, RunContextHolder.conversationId), raw))
            }
        }
        return candidates.asSequence()
            .mapNotNull { runCatching { it.canonicalFile }.getOrNull() }
            .firstOrNull { it.isDirectory || it.isFile }
    }

    private suspend fun downloadArtifact(
        token: String,
        jobId: String,
        total: Long,
        onOutput: suspend (String) -> Unit,
    ): ByteArray {
        if (total <= 0 || total > 300L * 1024 * 1024) throw CloudException("云端产物大小异常：$total")
        val out = ByteArrayOutputStream(total.toInt().coerceAtLeast(1024))
        var offset = 0L
        var lastPercent = -1
        val chunk = 256 * 1024
        while (offset < total) {
            currentCoroutineContext().ensureActive()
            val r = call(
                "GET",
                "/api/kai/cloud/jobs/$jobId/artifact/chunk?offset=$offset&len=$chunk",
                token,
            )
            if (r.code != 200) throw CloudException(explain(r))
            val b64 = r.obj?.get("b64")?.jsonPrimitive?.contentOrNull.orEmpty()
            if (b64.isBlank()) break
            val part = Base64.decode(b64, Base64.NO_WRAP)
            if (part.isEmpty()) break
            out.write(part)
            offset += part.size
            val percent = ((offset * 100) / total).toInt()
            if (percent >= lastPercent + 20 || offset >= total) {
                lastPercent = percent
                onOutput("下载产物：$percent%（${fmtSize(offset)} / ${fmtSize(total)}）\n")
            }
        }
        if (offset != total) throw CloudException("产物下载不完整（$offset / $total）")
        return out.toByteArray()
    }

    private fun saveArtifact(jobId: String, name: String?, bytes: ByteArray): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, "cloud-build/$jobId").apply { mkdirs() }
        val safeName = (name ?: "native.bin").replace(Regex("[^A-Za-z0-9._-]"), "_")
        val file = File(dir, safeName.ifBlank { "native.bin" })
        file.writeBytes(bytes)
        return file
    }

    // ------------------------------------------------------------------ 云端交互

    private data class Capability(
        val id: String,
        val name: String,
        val inputKind: String,
        val outputKind: String,
        val installable: Boolean,
        /** 单个输入文件上限（MB，服务端按能力下发；null = 未声明）。 */
        val maxInputMb: Long? = null,
        /** 该能力单次任务最长可跑多少秒（服务端下发；null = 用默认）。 */
        val timeoutSec: Long? = null,
    )

    private data class DirectUpload(
        val url: String,
        val token: String,
        val chunkBytes: Int,
    )

    private data class CloudConfig(
        val allowed: Boolean,
        val plan: String,
        val chunkKb: Int,
        val maxZipMb: Int,
        val capabilities: List<Capability>,
    )

    private data class JobStatus(
        val state: String,
        val durationMs: Long,
        val apkName: String?,
        val apkSize: Long,
        val apkSha256: String?,
        val artifactName: String? = null,
        val artifactSize: Long = 0L,
        val artifactSha256: String? = null,
        val artifactKind: String? = null,
        val artifactDeleted: Boolean = false,
        val errorCode: String? = null,
        val logTail: String,
        val logSize: Long = 0L,
        val error: String?,
        val stage: String = "",
        val uploadPercent: Int? = null,
        val elapsedMsServer: Long? = null,
        val tasksDone: Int? = null,
        val lastTask: String? = null,
        val queueAhead: Int? = null,
        val etaSec: Long? = null,
        /** 分析类任务的细粒度步骤（unzip/scan/decompile/… 的用户可读说明）。 */
        val detail: String? = null,
        /** 当前第几步（1 起；服务端 2026-11-20 起按 analyze.sh 的步骤计划上报）。 */
        val step: Int? = null,
        val stepsTotal: Int? = null,
        /** 该步内的百分比（不知道就是 null，UI 不画假进度）。 */
        val stepPct: Int? = null,
        /** 本次分析的完整步骤计划（阶段 id 顺序）。 */
        val stepsPlan: List<String> = emptyList(),
    )

    private data class HttpJson(val code: Int, val obj: JsonObject?) {
        val message: String
            get() = obj?.get("error")?.jsonPrimitive?.contentOrNull
                ?: obj?.get("message")?.jsonPrimitive?.contentOrNull
                ?: ""
    }

    private fun call(
        method: String,
        path: String,
        token: String,
        body: JsonObject? = null,
    ): HttpJson {
        val requestBody = if (method == "POST") {
            (body ?: buildJsonObject { }).toString().toRequestBody(JSON_MEDIA)
        } else {
            null
        }
        val request = Request.Builder()
            .url(KaiAccountClient.BASE_URL + path)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/json")
            .method(method, requestBody)
            .build()
        client.newCall(request).execute().use { resp ->
            val text = runCatching { resp.body?.string() }.getOrNull().orEmpty()
            val obj = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()
            return HttpJson(resp.code, obj)
        }
    }

    private fun fetchConfig(token: String): CloudConfig {
        val r = call("GET", "/api/kai/cloud/config", token)
        if (r.code != 200) throw CloudException(explain(r))
        val o = r.obj ?: throw CloudException("云端配置解析失败")
        val caps = o["capabilities"]?.jsonArray
            ?.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val limits = obj["limits"]?.jsonObject
                Capability(
                    id = id,
                    name = obj["name"]?.jsonPrimitive?.contentOrNull ?: id,
                    inputKind = obj["input_kind"]?.jsonPrimitive?.contentOrNull ?: "",
                    outputKind = obj["output_kind"]?.jsonPrimitive?.contentOrNull ?: "",
                    installable = obj["installable"]?.jsonPrimitive?.booleanOrNull == true,
                    maxInputMb = limits?.get("max_input_mb")?.jsonPrimitive?.longOrNull,
                    timeoutSec = limits?.get("timeout_sec")?.jsonPrimitive?.longOrNull
                        ?: limits?.get("build_timeout_sec")?.jsonPrimitive?.longOrNull,
                )
            }
            .orEmpty()
        return CloudConfig(
            allowed = o["allowed"]?.jsonPrimitive?.booleanOrNull == true,
            plan = o["plan"]?.jsonPrimitive?.contentOrNull ?: "free",
            chunkKb = o["chunk_kb"]?.jsonPrimitive?.intOrNull ?: 384,
            maxZipMb = o["max_zip_mb"]?.jsonPrimitive?.intOrNull ?: 800,
            capabilities = caps,
        )
    }

    private fun createJob(
        token: String,
        size: Long,
        capability: String = "android_build",
        nativeMode: String? = null,
        nativeOutput: String? = null,
        options: JsonObject? = null,
    ): String {
        val body = buildJsonObject {
            put("declared_size", size)
            if (capability != "android_build") {
                put("capability", capability)
                put("native_mode", nativeMode ?: "shared")
                put("native_output", nativeOutput.orEmpty())
            }
            if (options != null) put("options", options)
        }
        val r = call("POST", "/api/kai/cloud/jobs", token, body)
        if (r.code == 429 || r.obj?.get("code")?.jsonPrimitive?.contentOrNull == "busy") {
            val queue = r.obj?.get("queue")?.jsonPrimitive?.contentOrNull ?: "?"
            val retry = r.obj?.get("retry_after")?.jsonPrimitive?.contentOrNull ?: "30"
            throw CloudBusyException(queue, retry)
        }
        if (r.code != 200 && r.code != 202) throw CloudException(explain(r))
        return r.obj?.get("job_id")?.jsonPrimitive?.contentOrNull
            ?: throw CloudException("云端没有返回任务号")
    }

    private suspend fun uploadProject(
        token: String,
        jobId: String,
        zip: File,
        fallbackChunkBytes: Int,
        onOutput: suspend (String) -> Unit,
    ) {
        val direct = fetchDirectUpload(token, jobId)
        if (direct != null) {
            try {
                directUpload(jobId, direct, zip, onOutput)
                return
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                onOutput("直传中断，切换分片续传…\n")
            }
        }
        val offset = serverUploadOffset(token, jobId, zip.length()) ?: 0L
        uploadZip(token, jobId, zip, fallbackChunkBytes, onOutput, startOffset = offset)
    }

    private fun fetchDirectUpload(token: String, jobId: String): DirectUpload? {
        return runCatching {
            val r = call("GET", "/api/kai/cloud/jobs/$jobId/direct-token", token)
            if (r.code != 200) return null
            val o = r.obj ?: return null
            val url = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val dt = o["token"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (url.isBlank() || dt.isBlank()) return null
            DirectUpload(
                url = url.trimEnd('/'),
                token = dt,
                chunkBytes = (o["chunk_bytes"]?.jsonPrimitive?.intOrNull ?: (8 * 1024 * 1024))
                    .coerceIn(256 * 1024, 64 * 1024 * 1024),
            )
        }.getOrNull()
    }

    private suspend fun directUpload(
        jobId: String,
        direct: DirectUpload,
        zip: File,
        onOutput: suspend (String) -> Unit,
    ) {
        val total = zip.length()
        var offset = 0L
        var lastPercent = -1
        var retries = 0
        while (offset < total) {
            currentCoroutineContext().ensureActive()
            val chunk = readChunk(zip, offset, direct.chunkBytes) ?: break
            val url = direct.url + "/upload/" + jobId +
                "?offset=" + offset + "&token=" + java.net.URLEncoder.encode(direct.token, "UTF-8")
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "okhttp/4.12.0")
                    .post(chunk.toRequestBody("application/octet-stream".toMediaType()))
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw CloudException("直传失败 HTTP ${resp.code}")
                }
                offset += chunk.size
                retries = 0
                val percent = ((offset * 100) / total).toInt().coerceIn(0, 100)
                if (percent >= lastPercent + 10 || offset >= total) {
                    lastPercent = percent
                    onOutput("[cloud-progress] upload=$percent\n")
                    onOutput("上传项目：$percent%（${fmtSize(offset)} / ${fmtSize(total)}）\n")
                }
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                retries++
                if (retries >= 4) throw t
                onOutput("直传中断，正在重试（${retries}/4）…\n")
                kotlinx.coroutines.delay((1000L * retries).coerceAtMost(4000L))
            }
        }
        if (offset != total) throw CloudException("直传不完整（$offset / $total）")
    }

    private suspend fun uploadZip(
        token: String,
        jobId: String,
        zip: File,
        chunkBytes: Int,
        onOutput: suspend (String) -> Unit,
        startOffset: Long = 0L,
    ) {
        val total = zip.length()
        var offset = startOffset.coerceIn(0L, total)
        var lastPercent = -1
        var retries = 0
        suspend fun reportProgress() {
            val percent = if (total > 0) ((offset * 100) / total).toInt().coerceIn(0, 100) else 100
            if (percent >= lastPercent + 10 || offset >= total) {
                lastPercent = percent
                // UI 进度条用（标记行不进模型上下文，展示层会过滤）
                onOutput("[cloud-progress] upload=$percent\n")
                onOutput("上传项目：$percent%（${fmtSize(offset)} / ${fmtSize(total)}）\n")
            }
        }
        while (offset < total) {
            currentCoroutineContext().ensureActive()
            val chunk = readChunk(zip, offset, chunkBytes) ?: break
            try {
                val r = call(
                    "POST",
                    "/api/kai/cloud/jobs/$jobId/chunk",
                    token,
                    buildJsonObject {
                        put("offset", offset)
                        put("data_b64", Base64.encodeToString(chunk, Base64.NO_WRAP))
                    },
                )
                if (r.code != 200) throw CloudException(explain(r))
                offset += chunk.size
                retries = 0
                reportProgress()
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                retries++
                if (retries >= 6) {
                    // 重试到头：向服务端要真实已收字节，能对上就续传，不能就报错
                    val serverOffset = serverUploadOffset(token, jobId, total)
                    if (serverOffset != null && serverOffset > offset && serverOffset <= total) {
                        onOutput("上传中断，服务端已收到 ${fmtSize(serverOffset)}，从断点继续…\n")
                        offset = serverOffset
                        retries = 0
                        reportProgress()
                        continue
                    }
                    throw CloudException("上传中断且无法续传：${t.message ?: t.javaClass.simpleName}")
                }
                onOutput("上传中断，正在断点续传（${retries}/6）…\n")
                kotlinx.coroutines.delay((1000L * retries).coerceAtMost(5000L))
            }
        }
        if (offset != total) throw CloudException("上传不完整（$offset / $total）")
    }

    private fun readChunk(file: File, offset: Long, size: Int): ByteArray? {
        if (offset >= file.length()) return null
        java.io.FileInputStream(file).use { input ->
            var skipped = 0L
            while (skipped < offset) {
                val n = input.skip(offset - skipped)
                if (n <= 0) break
                skipped += n
            }
            val buf = ByteArray(size)
            var read = 0
            while (read < buf.size) {
                val n = input.read(buf, read, buf.size - read)
                if (n < 0) break
                read += n
            }
            return if (read <= 0) null else if (read == buf.size) buf else buf.copyOf(read)
        }
    }

    /** 断点续传：查询服务端已收字节数；任务已经离开 uploading 时视为传完。 */
    private fun serverUploadOffset(token: String, jobId: String, total: Long): Long? {
        val r = call("GET", "/api/kai/cloud/jobs/$jobId", token)
        if (r.code != 200) return null
        val o = r.obj ?: return null
        val state = o["state"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (state == "queued" || state == "running" || state == "succeeded") return total
        return o["zip_size"]?.jsonPrimitive?.longOrNull
    }

    private suspend fun finishUpload(token: String, jobId: String) {
        var last: Throwable? = null
        for (attempt in 1..3) {
            try {
                val r = call("POST", "/api/kai/cloud/jobs/$jobId/finish", token, buildJsonObject { })
                if (r.code == 429 || r.obj?.get("code")?.jsonPrimitive?.contentOrNull == "busy") {
                    throw CloudBusyException(
                        r.obj?.get("queue")?.jsonPrimitive?.contentOrNull ?: "?",
                        r.obj?.get("retry_after")?.jsonPrimitive?.contentOrNull ?: "30",
                    )
                }
                if (r.code == 200 || r.code == 202) return
                throw CloudException(explain(r))
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                last = t
                if (attempt < 3) kotlinx.coroutines.delay(1000L * attempt)
            }
        }
        throw last ?: CloudException("提交上传失败")
    }

    /**
     * 客户端等待上限 = 服务端该能力的任务超时 + 3 分钟收尾。
     * 2026-11-20 修复：旧版固定 25 分钟，而分析类能力服务端能跑 60 分钟，
     * 会出现"云端还在分析、手机端先报失败"的假超时。
     */
    private fun capabilityWaitMs(desc: Capability): Long {
        val serverSec = desc.timeoutSec?.takeIf { it > 0 } ?: 900L
        return (serverSec + 180L) * 1000L
    }

    private suspend fun waitForBuild(
        token: String,
        jobId: String,
        onOutput: suspend (String) -> Unit,
        maxWaitMs: Long = DEFAULT_WAIT_MS,
    ): JobStatus? {
        // 2026-11-20：等待上限按能力超时算（分析类最长 60 分钟）。旧版固定 25 分钟，
        // 会出现"服务端还在分析、手机端先报超时"的假失败。
        val waitBudget = maxWaitMs.coerceIn(MIN_WAIT_MS, MAX_WAIT_MS)
        val deadline = System.currentTimeMillis() + waitBudget
        val waitStartedAt = System.currentTimeMillis()
        var lastState = ""
        var lastLogLine = ""
        var lastProgressSignature = ""
        // 每看到一次真实进展（阶段/任务/日志变化）就刷新；安静超过阈值就问用户
        // 「继续等待 / 取消任务」——2026-11-13 用户要求，不再静默等 25 分钟。
        var lastProgressAt = waitStartedAt
        var lastPromptAt = 0L
        var promptCount = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val r = call("GET", "/api/kai/cloud/jobs/$jobId", token)
            if (r.code != 200) throw CloudException(explain(r))
            val o = r.obj ?: throw CloudException("任务状态解析失败")
            val status = JobStatus(
                state = o["state"]?.jsonPrimitive?.contentOrNull ?: "",
                durationMs = o["duration_ms"]?.jsonPrimitive?.longOrNull ?: 0L,
                apkName = o["apk_name"]?.jsonPrimitive?.contentOrNull,
                apkSize = o["apk_size"]?.jsonPrimitive?.longOrNull ?: 0L,
                apkSha256 = o["apk_sha256"]?.jsonPrimitive?.contentOrNull,
                artifactName = o["artifact_name"]?.jsonPrimitive?.contentOrNull,
                artifactSize = o["artifact_size"]?.jsonPrimitive?.longOrNull ?: 0L,
                artifactSha256 = o["artifact_sha256"]?.jsonPrimitive?.contentOrNull,
                artifactKind = o["artifact_kind"]?.jsonPrimitive?.contentOrNull,
                artifactDeleted = o["artifact_deleted"]?.jsonPrimitive?.booleanOrNull == true,
                errorCode = o["error_code"]?.jsonPrimitive?.contentOrNull,
                logTail = o["log_tail"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                logSize = o["log_size"]?.jsonPrimitive?.longOrNull ?: 0L,
                error = o["error"]?.jsonPrimitive?.contentOrNull,
                stage = o["stage"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                uploadPercent = o["upload_percent"]?.jsonPrimitive?.intOrNull,
                elapsedMsServer = o["elapsed_ms"]?.jsonPrimitive?.longOrNull,
                tasksDone = o["tasks_done"]?.jsonPrimitive?.intOrNull,
                lastTask = o["last_task"]?.jsonPrimitive?.contentOrNull,
                queueAhead = o["queue_ahead"]?.jsonPrimitive?.intOrNull,
                etaSec = o["eta_sec"]?.jsonPrimitive?.longOrNull,
                detail = o["detail"]?.jsonPrimitive?.contentOrNull,
                step = o["step"]?.jsonPrimitive?.intOrNull,
                stepsTotal = o["steps_total"]?.jsonPrimitive?.intOrNull,
                stepPct = o["step_pct"]?.jsonPrimitive?.intOrNull,
                stepsPlan = o["steps_plan"]?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive?.contentOrNull }
                    .orEmpty(),
            )
            // 给 UI 的进度标记（展示层过滤，不进模型上下文）
            val signature = status.stage + "|" + status.state + "|" + status.tasksDone + "|" + status.lastTask +
                "|" + status.queueAhead + "|" + status.detail + "|" + status.step + "|" + status.stepPct
            if (signature != lastProgressSignature) {
                lastProgressSignature = signature
                lastProgressAt = System.currentTimeMillis()
                val elapsedSec = (status.elapsedMsServer ?: 0L) / 1000
                onOutput(
                    buildString {
                        append("[cloud-progress] stage=").append(status.stage.ifBlank { status.state })
                        if (elapsedSec > 0) append(" elapsed=").append(elapsedSec)
                        status.tasksDone?.takeIf { it > 0 }?.let { append(" tasks=").append(it) }
                        status.lastTask?.takeIf { it.isNotBlank() }?.let { append(" task=").append(it) }
                        if (status.stage == "queued" || status.state == "queued") {
                            status.queueAhead?.let { append(" ahead=").append(it) }
                            status.etaSec?.let { append(" eta=").append(it) }
                        }
                        // 2026-11-20：分析步骤（第几步/共几步/完整计划），手机端据此显示"还剩哪些没做"
                        status.step?.takeIf { it > 0 }?.let { append(" step=").append(it) }
                        status.stepsTotal?.takeIf { it > 0 }?.let { append(" total=").append(it) }
                        status.stepPct?.takeIf { it in 0..100 }?.let { append(" pct=").append(it) }
                        if (status.stepsPlan.isNotEmpty()) {
                            append(" plan=").append(status.stepsPlan.joinToString(","))
                        }
                        status.detail?.takeIf { it.isNotBlank() }?.let {
                            append(" detail=").append(it.replace(Regex("\\s+"), " ").trim().take(160))
                        }
                        append('\n')
                    },
                )
            }
            if (status.state != lastState) {
                lastState = status.state
                lastProgressAt = System.currentTimeMillis()
                val label = when (status.state) {
                    "uploading" -> "已上传，等待编译"
                    "queued" -> "已排队，等待编译机"
                    "running" -> "云端环境构建中…"
                    "succeeded" -> "编译成功（${status.durationMs / 1000} 秒）"
                    "failed" -> "编译失败"
                    else -> "状态：${status.state}"
                }
                onOutput(label + "\n")
            }
            if (status.state == "running" || status.state == "queued") {
                val line = lastNonBlankLine(status.logTail)
                if (line.isNotBlank() && line != lastLogLine) {
                    lastLogLine = line
                    lastProgressAt = System.currentTimeMillis()
                    onOutput("编译日志：${line.take(160)}\n")
                }
            }
            when (status.state) {
                "succeeded" -> return status
                "failed" -> {
                    val reason = status.error.orEmpty()
                    // 2026-11-10：服务端给最后 24KB 日志，但真正的根因通常在中间
                    // （Gradle 的 "What went wrong"/"Could not resolve"），直接 takeLast
                    // 只会显示 daemon 堆栈尾部，用户/AI 都看不出失败原因。
                    val tail = extractBuildFailureLog(status.logTail)
                    val code = status.errorCode.orEmpty()
                    // 2026-11-10 新增：完整日志落盘，模型可用 read_file/search_files 查根因；
                    // 不再只靠 1.2KB 窗口猜。
                    val logFile = runCatching { saveFullLog(token, jobId, status.logSize, onOutput) }.getOrNull()
                    throw CloudException(
                        buildString {
                            append("云端环境执行失败（")
                            append(reason.ifBlank { code.ifBlank { "BUILD_FAILED" } })
                            if (code.isNotBlank() && code != reason) append("，错误码 $code")
                            append("）")
                            if (tail.isNotBlank()) append("\n最近日志：\n").append(tail)
                            if (logFile != null) {
                                append("\n完整日志：").append(logFile.absolutePath)
                                append("（").append(fmtSize(logFile.length())).append("）")
                                append("\n可用 read_file / search_files 查看，定位后修改再重试。")
                            } else if (status.logSize > 0) {
                                append("\n（完整日志下载失败，只有上面的窗口）")
                            }
                        },
                    )
                }
            }
            // 长时间没有任何进展：问用户「继续等待 / 取消任务」，不再静默挂住。
            // 2026-11-18 真机实测两处修正：
            // ①排队状态阈值放宽到 15 分钟（CloudWaitPolicy.QUEUED_QUIET_MS）——排队等待是常态，
            //   3 分钟就问是把正常等待误报成异常；
            // ②弹卡与轮询**并发**——旧实现 askForAnswer 挂起整个轮询循环，任务 6 秒跑完了
            //   流程还卡在弹卡等用户点击（实测抓到：产物已 ack 清理、UI 仍显示排队中）。
            //   现在：用户先答走原逻辑；任务先到终态 → 撤卡继续收尾。
            val now = System.currentTimeMillis()
            if (CloudWaitPolicy.shouldAsk(
                    now, lastProgressAt, lastPromptAt, promptCount,
                    isQueued = status.state == "queued",
                )
            ) {
                onOutput("云端任务等待较久，确认是否继续等待…\n")
                var answer: QuestionGate.Answer? = null
                var taskFinishedFirst = false
                coroutineScope {
                    val askJob = async(
                        start = kotlinx.coroutines.CoroutineStart.ATOMIC,
                    ) {
                        questions.askForAnswer(
                            CloudWaitPolicy.questionTitle(
                                waitedMs = now - lastProgressAt,
                                stageLabel = status.detail?.takeIf { it.isNotBlank() }
                                    ?: status.lastTask?.takeIf { it.isNotBlank() }
                                    ?: status.stage.ifBlank { status.state },
                            ),
                            listOf(
                                QuestionGate.Option(CloudWaitPolicy.OPTION_WAIT, "有进展会继续显示，也可以随时再取消"),
                                QuestionGate.Option(CloudWaitPolicy.OPTION_CANCEL, "在云端终止这次任务并立即结束"),
                            ),
                        )
                    }
                    while (true) {
                        if (askJob.isCompleted) {
                            answer = runCatching { askJob.await() }.getOrNull()
                            break
                        }
                        // 2 秒心跳：任务先到终态 → 撤卡，让循环顶部的终态分支收尾
                        val peek = runCatching { call("GET", "/api/kai/cloud/jobs/$jobId", token).obj }.getOrNull()
                        val peekState = peek?.get("state")?.jsonPrimitive?.contentOrNull
                        if (peekState == "succeeded" || peekState == "failed") {
                            questions.cancelAll(RunContextHolder.conversationId)
                            askJob.cancel()
                            taskFinishedFirst = true
                            onOutput("云端任务已有结果（$peekState），继续处理…\n")
                            break
                        }
                        delay(2000)
                    }
                }
                if (taskFinishedFirst) {
                    lastProgressAt = System.currentTimeMillis()
                    continue
                }
                val ans = answer
                promptCount += 1
                lastPromptAt = System.currentTimeMillis()
                if (ans == null || !ans.answered) {
                    // 任务被停止 / 问题被新问题取代：云端不能继续烧算力。
                    cancelCloudJob(token, jobId)
                    currentCoroutineContext().ensureActive()
                    throw CloudCanceledException()
                }
                if (CloudWaitPolicy.isCancelAnswer(ans.text)) {
                    cancelCloudJob(token, jobId)
                    throw CloudCanceledException()
                }
                onOutput("继续等待云端任务…\n")
                lastProgressAt = System.currentTimeMillis()
            }
            if (System.currentTimeMillis() > deadline) {
                // 客户端超时但服务端可能还在跑：必须终止，否则继续烧服务器算力、用户还拿不到结果。
                runCatching { cancelCloudJob(token, jobId) }
                throw CloudException(
                    "等待云端环境超时（${waitBudget / 60_000} 分钟），已终止云端任务，避免继续占用算力。"
                        + "可以稍后重试，或改用本地环境。",
                )
            }
            delay(2000)
        }
    }

    /** 用户在等待提示里选择取消：云端任务已终止，这不是工具失败。 */
    private class CloudCanceledException : Exception("用户取消等待")

    /**
     * 下载云端任务完整日志到会话目录（cloud-logs/<jobId>-N.log）。
     * 只读、分片下载，最多 16MB；失败返回 null（不影响主错误信息）。
     */
    private suspend fun saveFullLog(
        token: String,
        jobId: String,
        totalSize: Long,
        onOutput: suspend (String) -> Unit,
    ): File? = withContext(Dispatchers.IO) {
        val dir = File(KaiHome.sessionPath(context, RunContextHolder.conversationId), "cloud-logs")
        if (!dir.isDirectory && !dir.mkdirs()) return@withContext null
        var n = 1
        var file = File(dir, "$jobId-$n.log")
        while (file.exists()) {
            n += 1
            file = File(dir, "$jobId-$n.log")
        }
        val maxBytes = 16L * 1024 * 1024
        val total = if (totalSize in 1..maxBytes) totalSize else maxBytes
        val chunk = 256 * 1024
        var written = 0L
        try {
            FileOutputStream(file).use { out ->
                while (written < total) {
                    currentCoroutineContext().ensureActive()
                    val r = call(
                        "GET",
                        "/api/kai/cloud/jobs/$jobId/log?offset=$written&len=" +
                            minOf(chunk.toLong(), total - written),
                        token,
                    )
                    if (r.code != 200) return@withContext null
                    val b64 = r.obj?.get("b64")?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (b64.isBlank()) break
                    val data = Base64.decode(b64, Base64.DEFAULT)
                    if (data.isEmpty()) break
                    out.write(data)
                    written += data.size
                    if (data.size < chunk) break
                }
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            runCatching { file.delete() }
            return@withContext null
        }
        if (!file.isFile || file.length() == 0L) {
            runCatching { file.delete() }
            return@withContext null
        }
        onOutput("[cloud-progress] stage=log-saved\n")
        file
    }

    private suspend fun downloadApk(
        token: String,
        jobId: String,
        total: Long,
        onOutput: suspend (String) -> Unit,
    ): ByteArray {
        if (total <= 0 || total > 300L * 1024 * 1024) throw CloudException("云端 APK 大小异常：$total")
        val out = ByteArrayOutputStream(total.toInt().coerceAtLeast(1024))
        var offset = 0L
        var lastPercent = -1
        val chunk = 256 * 1024
        while (offset < total) {
            currentCoroutineContext().ensureActive()
            val r = call(
                "GET",
                "/api/kai/cloud/jobs/$jobId/apk/chunk?offset=$offset&len=$chunk",
                token,
            )
            if (r.code != 200) throw CloudException(explain(r))
            val b64 = r.obj?.get("b64")?.jsonPrimitive?.contentOrNull.orEmpty()
            if (b64.isBlank()) break
            val part = Base64.decode(b64, Base64.NO_WRAP)
            if (part.isEmpty()) break
            out.write(part)
            offset += part.size
            val percent = ((offset * 100) / total).toInt()
            if (percent >= lastPercent + 20 || offset >= total) {
                lastPercent = percent
                onOutput("下载 APK：$percent%（${fmtSize(offset)} / ${fmtSize(total)}）\n")
            }
        }
        if (offset != total) throw CloudException("APK 下载不完整（$offset / $total）")
        return out.toByteArray()
    }

    private suspend fun cancelCloudJob(token: String, jobId: String?) {
        val id = jobId ?: return
        withContext(NonCancellable) {
            runCatching { call("POST", "/api/kai/cloud/jobs/$id/cancel", token) }
        }
    }

    // ------------------------------------------------------------------ 本地打包/保存

    private fun resolveProjectDir(raw: String): File? {
        val base = when {
            raw.startsWith("/") -> File(raw)
            !WorkspaceHolder.workspace.isNullOrBlank() -> File(WorkspaceHolder.workspace!!, raw)
            else -> File(KaiHome.sessionPath(context, RunContextHolder.conversationId), raw)
        }
        val dir = runCatching { base.canonicalFile }.getOrNull() ?: return null
        if (!dir.isDirectory) return null
        return dir
    }

    /** 打包项目目录（排除构建产物/仓库/本地路径等无关或敏感文件）。返回临时 zip 与体积画像。 */
    internal fun packProject(
        root: File,
        maxBytes: Long,
        requireAndroid: Boolean = true,
        includeApk: Boolean = false,
    ): PackedCloudInput? {
        val cache = File(context.cacheDir, "cloud-build").apply { mkdirs() }
        val zip = File.createTempFile("kai-cloud-", ".zip", cache)
        var count = 0
        var total = 0L
        var largestName = ""
        var largestBytes = 0L
        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(zip))).use { zos ->
                root.walkTopDown()
                    .onEnter { dir -> dir == root || !cloudBuildExcludedDir(dir.name) }
                    .filter { file ->
                        file.isFile && cloudBuildAccepts(file.name, includeApk)
                    }
                    .forEach { file ->
                        val rel = if (root.isFile) file.name else cloudBuildRelPath(root, file)
                        if (rel.isBlank()) return@forEach
                        if (total + file.length() > maxBytes) {
                            throw CloudException("项目压缩后超过 ${maxBytes / 1024 / 1024}MB 限制")
                        }
                        zos.putNextEntry(ZipEntry(rel))
                        file.inputStream().use { it.copyTo(zos) }
                        zos.closeEntry()
                        total += file.length()
                        count++
                        if (file.length() > largestBytes) {
                            largestBytes = file.length()
                            largestName = rel
                        }
                    }
            }
            if (count == 0 || (!root.isFile && requireAndroid && !hasGradleProject(root))) {
                zip.delete()
                return null
            }
            return PackedCloudInput(zip, largestName, largestBytes, total, count)
        } catch (t: Throwable) {
            zip.delete()
            if (t is CloudException) throw t
            return null
        }
    }

    private fun hasGradleProject(root: File): Boolean {
        if (File(root, "settings.gradle").isFile || File(root, "settings.gradle.kts").isFile) return true
        return root.listFiles()?.any { it.isDirectory && (
            File(it, "settings.gradle").isFile || File(it, "settings.gradle.kts").isFile
            ) } == true
    }

    private fun saveApk(jobId: String, name: String?, bytes: ByteArray): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, "cloud-build/$jobId").apply { mkdirs() }
        val safeName = (name ?: "app-debug.apk").replace(Regex("[^A-Za-z0-9._-]"), "_")
        val file = File(dir, safeName.ifBlank { "app-debug.apk" })
        file.writeBytes(bytes)
        return file
    }

    /** 拉起系统安装方式选择（用户自己选"软件包安装程序"或其它工具）。返回给用户看的说明。 */
    private fun launchInstaller(apk: File): String {
        return try {
            if (Build.VERSION.SDK_INT >= 26 && !context.packageManager.canRequestPackageInstalls()) {
                val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                    .setData(Uri.parse("package:" + context.packageName))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { context.startActivity(intent) }
                "APK 已保存：${apk.absolutePath}（需要允许安装未知应用，已打开设置页）"
            } else {
                // 2026-11-09 用户明确要求：不要强制系统安装器，交给用户自己选择安装方式。
                // ACTION_VIEW + FileProvider 会弹系统"选择应用"（装包工具/文件管理器等），
                // 由用户自己决定用哪个装；KAI 不做静默安装、也不替用户选。
                val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", apk)
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                "APK 已保存：${apk.absolutePath}（已打开系统安装方式选择，请选择你常用的安装工具）"
            }
        } catch (t: Throwable) {
            "APK 已保存：${apk.absolutePath}（启动安装方式选择失败：${t.javaClass.simpleName}）"
        }
    }

    // ------------------------------------------------------------------ 小工具

    private class CloudException(message: String) : Exception(message)

    /** 云端队列满：不是错误，是让用户在"继续等/本地编译/付费优先"里选。 */
    private class CloudBusyException(val queue: String, val retryAfter: String) :
        Exception("云端环境繁忙，排队 $queue 个任务，约 $retryAfter 秒后可重试")

    private fun explain(r: HttpJson): String = when (r.code) {
        401 -> "登录已失效，请重新登录后再试"
        403 -> if (r.obj?.get("code")?.jsonPrimitive?.contentOrNull == "feature_required") {
            "云端环境是会员功能，请先开通会员后再试"
        } else {
            r.message.ifBlank { "当前账号没有云端编译权限" }
        }
        413 -> "项目太大，超过云端限制"
        429 -> if (r.obj?.get("code")?.jsonPrimitive?.contentOrNull == "quota_exceeded") {
            "今日云端额度已用完（会员按天重置）。明天再试，或在会员页升级套餐。"
        } else {
            "请求太频繁，请稍后再试"
        }
        502, 503, 504 -> "云端环境暂时不可用，请稍后再试"
        else -> r.message.ifBlank { "云端返回错误（HTTP ${r.code}）" }
    }

    private fun friendlyError(t: Throwable): String = when (t) {
        is CloudBusyException -> "云端环境繁忙（排队 ${t.queue} 个）。请不要再自行等待/重试，把选择交给用户：继续等待 / 使用本地环境。\n[cloud-busy] queue=${t.queue} retry_after=${t.retryAfter}"
        is CloudException -> t.message ?: "云端环境执行失败"
        is java.net.UnknownHostException -> "网络不可用，请检查网络后重试"
        is javax.net.ssl.SSLException -> "安全连接失败（证书/代理），请检查网络后重试"
        is java.io.IOException -> "网络或文件读写失败：${t.message ?: t.javaClass.simpleName}"
        else -> t.message ?: t.javaClass.simpleName
    }

    private fun fmtSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format("%.2f MB", bytes / 1024.0 / 1024.0)
        bytes >= 1024 -> String.format("%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun lastNonBlankLine(text: String): String =
        text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            // 进度标记是给 UI 的协议行，不能当"编译日志"显示给用户
            .lastOrNull { !it.startsWith("[cloud-progress]") && !it.startsWith("[native-task]") }
            ?: ""

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private companion object {
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        /** 旧工具（android/native 编译）没拿到能力元数据时的等待上限。 */
        const val DEFAULT_WAIT_MS = 25 * 60 * 1000L
        const val MIN_WAIT_MS = 5 * 60 * 1000L
        const val MAX_WAIT_MS = 75 * 60 * 1000L
    }
}

// ---------------------------------------------------------------------------
// 打包规则（internal 便于单测）：排除构建产物/版本库/本机路径/安装包等
// ---------------------------------------------------------------------------

/**
 * 从 Gradle 日志尾部提取"根因段"，而不是无条件取最后 1200 字。
 *
 * 服务端 tail_text 返回最后 24KB；失败时 Gradle 把真正的错误
 * （What went wrong / FAILURE: / Could not resolve / Plugin [id: ...]）
 * 放在堆栈尾部之前，最后几行通常只是 daemon 退出信息。
 * 按优先级找 anchor，命中后从 anchor 前 200 字开始截 maxChars；
 * 找不到才退回 takeLast。
 */
internal fun extractBuildFailureLog(logTail: String, maxChars: Int = 1_200): String {
    val text = logTail.trim()
    if (text.isEmpty()) return ""
    val anchors = listOf(
        "What went wrong",
        "FAILURE:",
        "Execution failed for task",
        "Could not resolve",
        "Plugin [id:",
        "Caused by:",
        "error:",
        "e: ",
    )
    val lower = text.lowercase()
    for (anchor in anchors) {
        val idx = lower.indexOf(anchor.lowercase())
        if (idx < 0) continue
        val start = (idx - 200).coerceAtLeast(0)
        val end = (start + maxChars).coerceAtMost(text.length)
        return text.substring(start, end).trim()
    }
    return text.takeLast(maxChars)
}

internal fun cloudBuildExcludedDir(name: String): Boolean = when (name) {
    "build", ".gradle", ".git", ".idea", ".cxx", "node_modules", "__pycache__" -> true
    else -> false
}

internal fun cloudBuildExcludedFile(name: String): Boolean {
    val lower = name.lowercase()
    if (name == "local.properties" || name == ".DS_Store") return true
    return lower.endsWith(".apk") || lower.endsWith(".aab") || lower.endsWith(".zip") ||
        lower.endsWith(".keystore") || lower.endsWith(".jks") || lower.endsWith(".log") ||
        lower.endsWith(".hprof")
}

/** 分析任务要上传 APK/SO 样本，允许 .apk 通过（普通构建仍排除安装包）。 */
internal fun cloudBuildAccepts(name: String, includeApk: Boolean): Boolean =
    !cloudBuildExcludedFile(name) || (includeApk && name.lowercase().endsWith(".apk"))

/** zip 内相对路径统一用 '/'（Windows 路径也要转）。 */
internal fun cloudBuildRelPath(root: File, file: File): String =
    runCatching {
        root.toPath().relativize(file.toPath()).toString().replace(File.separatorChar, '/')
    }.getOrDefault("")

// ---------------------------------------------------------------------------
// 上传前容量预判（2026-11-20 用户要求）：
// "几百 MB 的 SO 传上去是不是太为难服务器？受不了就别分析，白浪费用户时间。"
// 服务端按能力下发 limits.max_input_mb（单文件上限），客户端打包后先用最大的单文件比一遍；
// 超限 → 直接拒绝并给替代方案（不传、不排队、不烧算力）；服务端 finish 时再校验一次防绕过。
// ---------------------------------------------------------------------------

/** 打包结果 + 体积画像。 */
internal data class PackedCloudInput(
    val file: File,
    val largestName: String,
    val largestBytes: Long,
    val totalBytes: Long,
    val fileCount: Int,
) {
    val stats: CloudInputStats
        get() = CloudInputStats(largestName, largestBytes, totalBytes, fileCount)
}

internal data class CloudInputStats(
    val largestName: String = "",
    val largestBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val fileCount: Int = 0,
)

/**
 * 上传前容量预判。返回 null = 可以上传；返回字符串 = 给用户/模型看的拒绝原因 + 替代方案。
 *
 * 用「最大的单个文件」而不是 zip 总大小：云端分析只吃目标二进制，几 MB 的
 * 附带依赖不该连累判断；而真正拖垮服务器的是单个超大 .so/.apk/.pak。
 */
internal fun cloudInputRejectReason(
    capabilityId: String,
    capabilityName: String,
    maxInputMb: Long?,
    stats: CloudInputStats,
): String? {
    val limit = maxInputMb ?: return null
    if (limit <= 0 || stats.largestBytes <= limit * 1024 * 1024) return null
    val sizeMb = (stats.largestBytes + 1024 * 1024 - 1) / (1024 * 1024)
    return buildString {
        append("样本太大，云端跑不完：「").append(capabilityName).append("」单文件上限 ")
        append(limit).append("MB，这次最大的文件是 ")
        append(stats.largestName.ifBlank { "未命名文件" }).append("（").append(sizeMb).append("MB）。")
        append("已在上传前拦下，不占你的流量、也不浪费等待时间。\n")
        append("建议：").append(cloudInputSuggestion(capabilityId))
    }
}

/** 超限后的替代方案（按能力给具体可操作的下一步）。 */
internal fun cloudInputSuggestion(capabilityId: String): String = when (capabilityId) {
    "binary_analysis" ->
        "改用 native_analysis 先做快速特征扫描（架构/加固/符号/可疑字符串，几分钟出结果）；" +
            "或只上传目标 .so，并用 options 传 ghidra_mode=targeted + ghidra_targets 只反编译指定函数。"
    "reverse_pipeline" ->
        "只上传 APK 本体（不要把整机目录或其它大文件一起打包），或改用 apk_analysis。"
    "apk_analysis" -> "只上传 APK 本体，不要把整个目录或其它样本一起打包。"
    "native_analysis" -> "只上传目标 .so/.elf 文件，不要整个目录打包。"
    "unity_analysis" -> "只上传 libil2cpp.so 与 global-metadata.dat，不要带资源包。"
    else -> "只上传目标文件，把无关的大文件（资源包/日志/备份）去掉后再传；或先用更轻的能力摸底。"
}

/** 大样本但没超限时的预告，避免用户以为云端卡住。返回 null = 不用提示。 */
internal fun cloudInputLargeNotice(
    capabilityName: String,
    maxInputMb: Long?,
    stats: CloudInputStats,
): String? {
    val limit = maxInputMb ?: return null
    if (limit <= 0) return null
    if (stats.largestBytes < limit * 1024 * 1024 * 6 / 10) return null
    val sizeMb = (stats.largestBytes + 1024 * 1024 - 1) / (1024 * 1024)
    return "样本较大（${sizeMb}MB，接近 ${limit}MB 上限）：「$capabilityName」可能要跑几分钟到几十分钟，" +
        "进度会持续显示，随时可以取消。"
}








