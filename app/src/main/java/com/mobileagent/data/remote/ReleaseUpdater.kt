package com.mobileagent.data.remote

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.mobileagent.BuildConfig
import com.mobileagent.data.repo.ContentSyncRules
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 应用内更新：检查 `/api/kai/update` → 下载安装包（sha256 校验）→ 拉起系统安装器。
 *
 * 为什么需要它（用户问"怎么才能触发更新"时暴露的缺口）：服务端 `/api/kai/update`
 * 与「版本发布」管理页早已就位，但 App 端从没写过检查代码——发什么版本都到不了用户。
 *
 * 信任边界（这是"下载并安装可执行文件"，按最严的来）：
 * - 安装包地址**只接受两种**：与官方后端同源的相对路径（拼 BASE_URL）、或 https 且
 *   host 与 BASE_URL 完全一致——服务器被投毒指向别的域名也装不进来；
 * - 下载完**必须过 sha256**（服务端发布时记录；不一致直接删包报失败，宁旧不错）；
 * - 一律走系统安装器（不静默安装）：最终安装与否由用户在系统界面确认。
 */
@Singleton
class ReleaseUpdater @Inject constructor(
    private val json: Json,
    private val http: OkHttpClient,
    @ApplicationContext private val context: Context,
) {

    /** 服务器 `/api/kai/update` 返回的最新版本信息。 */
    data class UpdateInfo(
        val versionCode: Int,
        val versionName: String,
        val notes: String,
        val force: Boolean,
        /** 已做同源校验的下载地址；空 = 该版本还没上传安装包。 */
        val apkUrl: String,
        val apkSha256: String,
        /**
         * 备用镜像下载地址（2026-11-02）：服务端 `apk_urls` 里与主站不同域名的 https 直链。
         * 镜像只影响下载速度；完整性仍靠 [ReleaseUpdateRules.verifySha256]。
         */
        val mirrorUrls: List<String> = emptyList(),
    )

    enum class InstallResult { LAUNCHED, NEED_UNKNOWN_SOURCES_PERMISSION, FAILED }

    /**
     * 上一次 [check] 是否因网络/服务器异常失败。
     *
     * 为什么需要：check() 用 null 同时表示"没有新版本"和"请求失败"（自动检查时静默是对的）；
     * 但设置页的**手动检查**要把两者说清楚，否则用户分不清"已是最新"还是"没连上"。
     */
    @Volatile
    var lastCheckFailed: Boolean = false
        private set

    /** 请求单独一套超时：26MB 包给 10 分钟（共享 client 是给流式推理用的 300s）。 */
    private val downloadHttp: OkHttpClient = http.newBuilder()
        .callTimeout(10, TimeUnit.MINUTES)
        .build()

    /**
     * 检查更新（无需登录）。返回 null = 无更新或网络失败（静默）；
     * 调方据 [UpdateInfo.force] 决定弹窗能否关掉。
     */
    suspend fun check(channel: String = "stable"): UpdateInfo? = withContext(Dispatchers.IO) {
        lastCheckFailed = false
        // 开源版没有后端：检查更新直接视为"无更新"，不发请求、不报错。
        if (!KaiServerConfig.isConfigured) return@withContext null
        val url = KaiAccountClient.BASE_URL + "/api/kai/update?channel=" + channel +
            "&versionCode=" + BuildConfig.VERSION_CODE
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .get()
            .build()
        try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    lastCheckFailed = true
                    return@withContext null
                }
                val root = json.parseToJsonElement(response.body?.string().orEmpty()) as? JsonObject
                if (root == null) {
                    lastCheckFailed = true
                    return@withContext null
                }
                if ((root["has_update"] as? JsonPrimitive)?.content != "true") return@withContext null
                val latest = root["latest"] as? JsonObject ?: return@withContext null
                val code = ((latest["version_code"] as? JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0).toInt()
                if (code <= BuildConfig.VERSION_CODE) return@withContext null
                val rawMirrors = (latest["apk_urls"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.content }
                    .orEmpty()
                UpdateInfo(
                    versionCode = code,
                    versionName = (latest["version_name"] as? JsonPrimitive)?.content.orEmpty(),
                    notes = (latest["notes"] as? JsonPrimitive)?.content.orEmpty(),
                    force = (latest["force"] as? JsonPrimitive)?.content == "true",
                    apkUrl = ReleaseUpdateRules.resolveApkUrl(
                        (latest["apk_url"] as? JsonPrimitive)?.content.orEmpty(),
                        KaiAccountClient.BASE_URL,
                    ).orEmpty(),
                    apkSha256 = (latest["apk_sha256"] as? JsonPrimitive)?.content.orEmpty(),
                    mirrorUrls = ReleaseUpdateRules.resolveMirrorUrls(rawMirrors),
                )
            }
        } catch (_: Throwable) {
            lastCheckFailed = true
            null
        }
    }

    /**
     * 下载安装包到 App 外部目录（updates/ 下）。
     * - 已存在且 sha256 一致 → 直接复用（用户取消安装后再次点"立即更新"不必重下）；
     * - 先写 .part 再改名：中断不会留下可被当成"完整包"的半截文件；
     * - sha256 不一致 → 删包、返回 null（宁旧不错）。
     * @param onProgress 0~100；拿不到总长度时回调 -1（不确定进度）。
     */
    suspend fun download(info: UpdateInfo, onProgress: (Int) -> Unit): File? = withContext(Dispatchers.IO) {
        if (info.apkUrl.isBlank()) return@withContext null
        val dir = File(context.getExternalFilesDir(null), "updates").apply { mkdirs() }
        val dest = File(dir, "kai-" + info.versionCode + ".apk")
        // 复用手上已有的完整包
        if (dest.isFile && dest.length() > 0 &&
            ReleaseUpdateRules.verifySha256(info.apkSha256, ContentSyncRules.sha256HexOfFile(dest))
        ) {
            onProgress(100)
            return@withContext dest
        }
        val part = File(dir, dest.name + ".part")
        // 2026-11-02：主站失败自动换镜像（服务端 apk_urls），每个源都支持 .part 断点续传。
        // 慢网络下 7MB 包断一次就白下的问题，靠续传 + 换源解决；完整性仍由末尾 sha256 把关。
        val sources = (listOf(info.apkUrl) + info.mirrorUrls).distinct()
        var downloaded = false
        for (url in sources) {
            if (downloadFrom(url, part, onProgress)) {
                downloaded = true
                break
            }
        }
        if (!downloaded || !part.isFile || part.length() <= 0) {
            part.delete()
            return@withContext null
        }
        if (!ReleaseUpdateRules.verifySha256(info.apkSha256, ContentSyncRules.sha256HexOfFile(part))) {
            part.delete()
            return@withContext null
        }
        if (dest.exists()) dest.delete()
        if (!part.renameTo(dest)) {
            part.delete()
            return@withContext null
        }
        onProgress(100)
        dest
    }

    /** 从单个地址下载到 [part]（有旧 .part 时用 Range 续传）；成功返回 true。 */
    private fun downloadFrom(url: String, part: File, onProgress: (Int) -> Unit): Boolean = runCatching {
        var offset = if (part.isFile) part.length() else 0L
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.android.package-archive")
            .get()
        if (offset > 0) builder.header("Range", "bytes=$offset-")
        downloadHttp.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) return@runCatching false
            val body = response.body ?: return@runCatching false
            // 206 = 服务器接受了续传；200 = 不支持 Range，必须从头写
            if (offset > 0 && response.code != 206) offset = 0L
            val total = if (response.code == 206) body.contentLength() + offset else body.contentLength()
            var written = offset
            var lastPct = -2
            body.byteStream().use { input ->
                java.io.RandomAccessFile(part, "rw").use { output ->
                    output.seek(offset)
                    output.setLength(offset)
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        written += n
                        val pct = if (total > 0) ((written * 100) / total).toInt() else -1
                        if (pct != lastPct) {
                            lastPct = pct
                            onProgress(pct)
                        }
                    }
                }
            }
            true
        }
    }.getOrDefault(false)

    /**
     * 拉起系统安装器（必须经过用户确认，不静默安装）。
     * Android 8+ 未授权"安装未知应用"时，先跳到该开关的授权页。
     */
    fun install(apk: File): InstallResult {
        // 2026-11-09 用户拍板：不再由 App 额外校验安装包证书。
        // 理由：付费能力都在云端，安装包被改/重签名不构成绕过；而且改签名版本更新时，
        // 这里会先弹出"签名不一致"，用户以为 App 坏了。最终是否可安装仍由 Android
        // 系统安装器按"已安装包签名"判定，App 不再抢在系统前面误伤。
        return try {
            if (Build.VERSION.SDK_INT >= 26 && !context.packageManager.canRequestPackageInstalls()) {
                val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                    .setData(Uri.parse("package:" + context.packageName))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return InstallResult.NEED_UNKNOWN_SOURCES_PERMISSION
            }
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            InstallResult.LAUNCHED
        } catch (t: Throwable) {
            InstallResult.FAILED
        }
    }

}

/** 更新流程的纯逻辑（可单测）：下载地址同源校验、展示名、sha256 判定。 */
object ReleaseUpdateRules {

    /**
     * 安装包地址校验：只接受「相对路径（拼官方后端）」与「官方后端同 host 的地址」。
     * 其余（别的域名、空串、file 协议、带 userinfo 的地址）一律拒绝——防止被指向任意下载源。
     *
     * 用 HttpUrl 解析（不用字符串截取）：`https://api.example.com:443@evil.com/x` 的
     * 字符串前缀看着像官方域名，但真实 host 是 evil.com——旧实现会被这种写法绕过。
     * 同 host 的 http:// 自动升级为 https://（反代偶尔不回传 X-Forwarded-Proto）。
     */
    fun resolveApkUrl(raw: String, baseUrl: String): String? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        val base = baseUrl.trim().toHttpUrlOrNull() ?: return null
        if (t.startsWith("/")) {
            val resolved = base.resolve(t) ?: return null
            return resolved.newBuilder().scheme("https").build().toString()
        }
        val url = t.toHttpUrlOrNull() ?: return null
        // userinfo 是经典的"看着同源、实际不同 host"绕过手法：一律拒绝
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        if (!url.host.equals(base.host, ignoreCase = true)) return null
        return url.newBuilder().scheme("https").build().toString()
    }

    /** 展示用版本名：服务器没给名字时退回 "版本 N"。 */
    fun displayName(versionName: String, versionCode: Int): String =
        versionName.trim().ifBlank { "版本 " + versionCode }

    /**
     * 备用镜像地址（2026-11-02，配合服务端 `apk_urls`）：允许与官方后端**不同域名**的 https 直链。
     *
     * 为什么可以放宽同源限制：安装前仍会做 sha256 校验；安装包证书不再由 App 额外拦截。
     * （[verifySha256] / [verifySigner]），镜像只能提供错误文件、不能伪造官方包；
     * 这里只挡明显的坏地址（非 https、带 userinfo、localhost/私网 IP、单标签内网域名）。
     */
    fun resolveMirrorUrl(raw: String): String? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        val url = t.toHttpUrlOrNull() ?: return null
        if (!url.isHttps) return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        val host = url.host.lowercase()
        if (host == "localhost" || host == "::1") return null
        if (!host.contains('.')) return null
        if (PRIVATE_HOST_RE.containsMatchIn(host)) return null
        return url.toString()
    }

    /** 批量校验镜像列表：去重、保序；非法项直接丢弃（镜像只是加速，不能影响主流程）。 */
    fun resolveMirrorUrls(raw: List<String>): List<String> =
        raw.mapNotNull { resolveMirrorUrl(it) }.distinct()

    private val PRIVATE_HOST_RE = Regex(
        "^(127\\.|10\\.|192\\.168\\.|169\\.254\\.|172\\.(1[6-9]|2[0-9]|3[01])\\.)",
    )

    /**
     * sha256 判定：必须是 64 位十六进制且与下载内容一致。
     *
     * 旧实现「服务器没记录就放行」是个信任缺口：服务端记录被改坏/老记录无 sha 时，
     * 任意 APK 都能安装。更新包属于可执行文件，宁可不更新也不能装不可校验的包。
     */
    fun verifySha256(expected: String, actual: String): Boolean {
        val e = expected.trim()
        if (!SHA256_RE.matches(e)) return false
        return e.equals(actual.trim(), ignoreCase = true)
    }

    /**
     * 更新包签名证书判定（历史工具，2026-11-09 起安装流程不再调用）。
     * 保留纯函数与单测，避免以后要用时重写；当前产品决策是不额外拦安装包证书。
     */
    fun verifySigner(expected: String, actual: String?): Boolean {
        val e = expected.trim()
        if (!SHA256_RE.matches(e)) return false
        val a = actual?.trim().orEmpty()
        if (a.isEmpty()) return false
        return e.equals(a, ignoreCase = true)
    }

    private val SHA256_RE = Regex("^[0-9a-fA-F]{64}$")
}
